use crate::client::Transport;
use crate::error::{ErrorKind, Result};
use crate::Event;
use futures_util::{SinkExt, StreamExt};
use reqwest::Method;
use serde_json::{json, Value};
use std::collections::{HashSet, VecDeque};
use std::time::Duration;
use tokio::time::{interval_at, timeout, Instant, MissedTickBehavior};
use tokio_tungstenite::tungstenite::Message;

const PING_EVERY: Duration = Duration::from_secs(30); // the server answers the text "ping" with "pong"
const IDLE_LIMIT: Duration = Duration::from_secs(75); // no message for this long: the connection is gone
const SEEN_MAX: usize = 1000; // a reconnect replays from the last event, so a few can come twice

type Socket = tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>;

/// Which events a stream receives. All are optional.
#[derive(Default)]
pub struct StreamOptions {
    /// Only this agent's computer.
    pub agent_id: Option<String>,
    /// Event types ("mail.received") or families ("agent.*").
    pub types: Option<Vec<String>>,
    /// Start after this event id: pick up where an earlier stream stopped.
    pub after: Option<String>,
    /// Called each time the connection is made, the first time and after a reconnect.
    pub on_connect: Option<Box<dyn FnMut() + Send>>,
}

/// The organization's events as they happen, over one WebSocket the SDK keeps open. A dropped connection is
/// made again and picks up after the last event received, so nothing is missed and nothing comes twice.
///
/// ```no_run
/// # async fn demo(shoal: shoal::Shoal) -> shoal::Result<()> {
/// let mut events = shoal.stream(shoal::StreamOptions {
///     types: Some(vec!["mail.received".into(), "agent.*".into()]),
///     ..Default::default()
/// });
/// while let Some(event) = events.next().await? {
///     println!("{} {}", event.kind, event.data);
/// }
/// # Ok(()) }
/// ```
pub struct EventStream {
    t: Transport,
    opts: StreamOptions,
    ws: Option<Socket>,
    ping: tokio::time::Interval,
    seen: HashSet<String>,
    order: VecDeque<String>,
    backoff: Duration,
    closed: bool,
    pending_filter: bool,
    /// The id of the last event received.
    pub last_event_id: Option<String>,
}

impl EventStream {
    pub(crate) fn new(t: Transport, opts: StreamOptions) -> EventStream {
        let mut ping = interval_at(Instant::now() + PING_EVERY, PING_EVERY);
        ping.set_missed_tick_behavior(MissedTickBehavior::Delay);
        let last_event_id = opts.after.clone();
        EventStream {
            t,
            opts,
            ws: None,
            ping,
            seen: HashSet::new(),
            order: VecDeque::new(),
            backoff: Duration::from_millis(500),
            closed: false,
            pending_filter: false,
            last_event_id,
        }
    }

    /// Waits for the next event. `Ok(None)` once closed; an error only when trying again won't fix it (a revoked
    /// key, a bad filter).
    pub async fn next(&mut self) -> Result<Option<Event>> {
        loop {
            if self.closed {
                return Ok(None);
            }
            let Some(ws) = self.ws.as_mut() else {
                self.connect().await?;
                continue;
            };
            if self.pending_filter {
                self.pending_filter = false;
                let f = json!({ "op": "filter", "agent_id": self.opts.agent_id, "types": self.opts.types });
                let _ = ws.send(Message::text(f.to_string())).await;
            }
            let msg = tokio::select! {
                m = timeout(IDLE_LIMIT, ws.next()) => m,
                _ = self.ping.tick() => {
                    let _ = ws.send(Message::text("ping")).await;
                    continue;
                }
            };
            let text = match msg {
                Ok(Some(Ok(Message::Text(t)))) => t.to_string(),
                Ok(Some(Ok(Message::Close(_)))) | Ok(Some(Err(_))) | Ok(None) | Err(_) => {
                    // Closed by the server (a deploy asks everyone back), the network, or silence: connect again.
                    self.ws = None;
                    self.pause().await;
                    continue;
                }
                Ok(Some(Ok(_))) => continue, // pings are answered by the library; binary isn't used
            };
            if text == "pong" {
                continue;
            }
            let Ok(m) = serde_json::from_str::<Value>(&text) else { continue };
            match m.get("op").and_then(Value::as_str) {
                Some("hello") => {
                    self.backoff = Duration::from_millis(500);
                    if let Some(f) = self.opts.on_connect.as_mut() {
                        f();
                    }
                }
                Some("event") => {
                    let Ok(e) = serde_json::from_value::<Event>(m["event"].clone()) else { continue };
                    if !self.seen.insert(e.id.clone()) {
                        continue;
                    }
                    self.order.push_back(e.id.clone());
                    if self.order.len() > SEEN_MAX {
                        if let Some(old) = self.order.pop_front() {
                            self.seen.remove(&old);
                        }
                    }
                    self.last_event_id = Some(e.id.clone());
                    return Ok(Some(e));
                }
                _ => {}
            }
        }
    }

    /// Changes what the stream receives, now and after any reconnect. It is sent with the next `next()` call.
    pub fn set_filter(&mut self, agent_id: Option<String>, types: Option<Vec<String>>) {
        self.opts.agent_id = agent_id;
        self.opts.types = types;
        self.pending_filter = true;
    }

    pub async fn close(&mut self) {
        self.closed = true;
        if let Some(mut ws) = self.ws.take() {
            let _ = ws.close(None).await;
        }
    }

    async fn connect(&mut self) -> Result<()> {
        let mut body = json!({});
        if let Some(a) = &self.opts.agent_id {
            body["agent_id"] = json!(a);
        }
        if let Some(t) = &self.opts.types {
            body["types"] = json!(t);
        }
        if let Some(a) = &self.last_event_id {
            body["after"] = json!(a);
        }
        let link: Value = match self.t.request(Method::POST, "/stream", Some(&body), &[], Some(true)).await {
            Ok(v) => v,
            Err(e) if e.is_permanent() => {
                self.closed = true;
                return Err(e); // a bad key or filter doesn't get better by trying again
            }
            Err(e) if e.kind == ErrorKind::Refused => {
                self.closed = true;
                return Err(e);
            }
            Err(_) => {
                self.pause().await;
                return Ok(());
            }
        };
        let url = link.get("url").and_then(Value::as_str).unwrap_or_default().to_string();
        match timeout(Duration::from_secs(15), open(&url)).await {
            Ok(Ok(ws)) => {
                self.ws = Some(ws);
                self.pending_filter = false; // the link already carries the filter
                self.ping.reset();
            }
            _ => self.pause().await,
        }
        Ok(())
    }

    async fn pause(&mut self) {
        let wait = self.backoff.mul_f64(0.5 + rand::random::<f64>() / 2.0);
        tokio::time::sleep(wait).await;
        self.backoff = (self.backoff * 2).min(Duration::from_secs(30));
    }
}

/// Opens the WebSocket, through HTTPS_PROXY with a CONNECT tunnel when one is set (as reqwest does for the API),
/// since tungstenite dials directly.
async fn open(url: &str) -> std::result::Result<Socket, Box<dyn std::error::Error + Send + Sync>> {
    let u = reqwest::Url::parse(url)?;
    let host = u.host_str().ok_or("no host")?.to_string();
    let port = u.port_or_known_default().unwrap_or(443);
    match proxy_for(&u) {
        None => Ok(tokio_tungstenite::connect_async(url).await?.0),
        Some(proxy) => {
            use tokio::io::{AsyncReadExt, AsyncWriteExt};
            let mut tcp = tokio::net::TcpStream::connect(&proxy).await?;
            tcp.write_all(format!("CONNECT {host}:{port} HTTP/1.1\r\nHost: {host}:{port}\r\n\r\n").as_bytes()).await?;
            // Read the proxy's answer up to the blank line, a byte at a time so nothing of the tunnel is eaten.
            let mut head = Vec::new();
            let mut b = [0u8; 1];
            while !head.ends_with(b"\r\n\r\n") {
                if tcp.read(&mut b).await? == 0 || head.len() > 8192 {
                    return Err("the proxy closed the tunnel".into());
                }
                head.push(b[0]);
            }
            let status = String::from_utf8_lossy(&head);
            if !(status.starts_with("HTTP/1.1 200") || status.starts_with("HTTP/1.0 200")) {
                return Err(format!("the proxy refused the tunnel to {host}").into());
            }
            Ok(tokio_tungstenite::client_async_tls(url, tcp).await?.0)
        }
    }
}

/// The proxy for this address from HTTPS_PROXY / HTTP_PROXY (by scheme), unless NO_PROXY names the host.
fn proxy_for(u: &reqwest::Url) -> Option<String> {
    let var = |k: &str| std::env::var(k).or_else(|_| std::env::var(k.to_lowercase())).ok().filter(|v| !v.is_empty());
    let raw = if u.scheme() == "wss" { var("HTTPS_PROXY") } else { var("HTTP_PROXY") }?;
    let host = u.host_str()?;
    if let Some(no) = var("NO_PROXY") {
        for h in no.split(',').map(str::trim).filter(|h| !h.is_empty()) {
            let h = h.trim_start_matches('*').trim_start_matches('.');
            if h == "*" || host == h || host.ends_with(&format!(".{h}")) {
                return None;
            }
        }
    }
    let p = reqwest::Url::parse(&raw).ok()?;
    Some(format!("{}:{}", p.host_str()?, p.port_or_known_default().unwrap_or(80)))
}
