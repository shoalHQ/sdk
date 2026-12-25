//! Shoal: give each of your AI agents its own computer.
//!
//! ```no_run
//! # async fn demo() -> shoal::Result<()> {
//! let shoal = shoal::Shoal::new()?; // reads SHOAL_API_KEY
//! let pc = shoal.computer("agent-0042", serde_json::json!({ "blueprint": "bookkeeper" })).await?;
//! let answer = pc.agent().ask("What's on this computer?").await?;
//! # Ok(()) }
//! ```

mod agent;
mod browser;
mod callbacks;
mod client;
mod error;
mod stream;

pub use agent::{Agent, Run, RunStream, StreamEvent};
pub use browser::Browser;

/// The events meant for a person, as an app shows them. A stream link for an app carries only these.
pub const APP_EVENTS: [&str; 6] = ["agent.said", "agent.question", "agent.needs_approval", "agent.answered", "agent.failed", "agent.sent"];
pub use callbacks::verify_callback;
pub use client::{Builder, DEFAULT_BASE_URL, VERSION};
pub use error::{Error, ErrorKind, Result};
pub use stream::{EventStream, StreamOptions};

use client::{seg, Transport};
use reqwest::Method;
use serde::Deserialize;
use serde_json::{json, Map, Value};

/// The Shoal API. Cheap to clone; share one between tasks.
#[derive(Clone)]
pub struct Shoal {
    t: Transport,
}

/// An event: `{ id, type, org, agent_id, created_at, data }`, the same from a callback and from the live stream.
#[derive(Debug, Clone, Deserialize)]
pub struct Event {
    pub id: String,
    #[serde(rename = "type")]
    pub kind: String,
    /// The organization's slug.
    #[serde(default)]
    pub org: String,
    pub agent_id: Option<String>,
    pub created_at: String,
    #[serde(default)]
    pub data: Value,
}

/// One page of a list: the rows and the cursor for the next page.
#[derive(Debug, Clone, Deserialize)]
pub struct Page<T> {
    pub data: Vec<T>,
    pub next: Option<String>,
}

impl Shoal {
    /// A client with the defaults: the key from SHOAL_API_KEY.
    pub fn new() -> Result<Shoal> {
        Builder::default().build()
    }

    pub fn builder() -> Builder {
        Builder::default()
    }

    pub(crate) fn from_transport(t: Transport) -> Shoal {
        Shoal { t }
    }

    /// The computer for this agent id. The first call creates it with these options (blueprint, labels,
    /// internet, mail_allow, metadata, as JSON); every later call returns the same computer unchanged.
    pub async fn computer(&self, agent_id: &str, options: Value) -> Result<Computer> {
        let mut body = match options {
            Value::Object(m) => m,
            _ => Map::new(),
        };
        body.insert("agent_id".into(), json!(agent_id));
        let data = self.t.request(Method::POST, "/computers", Some(&Value::Object(body)), &[], Some(true)).await?;
        Ok(Computer::new(self.t.clone(), data))
    }

    /// The computer for this agent id, without creating one.
    pub async fn get_computer(&self, agent_id: &str) -> Result<Computer> {
        let data = self.t.request(Method::GET, &format!("/computers/{}", seg(agent_id)), None, &[], None).await?;
        Ok(Computer::new(self.t.clone(), data))
    }

    /// One page of computers, in agent id order. Pass the page's `next` as `after` for the following one.
    pub async fn computers(&self, label: Option<&str>, after: Option<&str>, limit: u32) -> Result<Page<Computer>> {
        let p: Page<ComputerData> = self
            .t
            .request(
                Method::GET,
                "/computers",
                None,
                &[("label", label.unwrap_or("").into()), ("after", after.unwrap_or("").into()), ("limit", limit.to_string())],
                None,
            )
            .await?;
        Ok(Page { data: p.data.into_iter().map(|d| Computer::new(self.t.clone(), d)).collect(), next: p.next })
    }

    /// One page of events, newest first. Pass the page's `next` as `before` for the following one.
    pub async fn events(&self, agent_id: Option<&str>, kind: Option<&str>, before: Option<&str>, limit: u32) -> Result<Page<Event>> {
        self.t
            .request(
                Method::GET,
                "/events",
                None,
                &[
                    ("agent_id", agent_id.unwrap_or("").into()),
                    ("type", kind.unwrap_or("").into()),
                    ("before", before.unwrap_or("").into()),
                    ("limit", limit.to_string()),
                ],
                None,
            )
            .await
    }

    /// Events as they happen, over a WebSocket the SDK keeps open: see [`EventStream`].
    pub fn stream(&self, options: StreamOptions) -> EventStream {
        EventStream::new(self.t.clone(), options)
    }

    /// A short-lived token for one computer, to hand to an app: it can use the computer's MCP server, drive its agent and open its live events, and nothing else in the organization.
    /// Returns `{ token, expires_at, agent_id, mcp_url }`. `ttl_secs` is 60 to 86400.
    pub async fn computer_session(&self, agent_id: &str, ttl_secs: u32) -> Result<Value> {
        self.t.request(Method::POST, &format!("/computers/{}/sessions", seg(agent_id)), Some(&json!({ "ttl_secs": ttl_secs })), &[], None).await
    }

    /// A connect link for live events, good for one minute, to hand to an app or browser: `{ url, expires_at }`.
    /// The app opens it with the mobile or browser SDK and never sees your key. The agent and types are signed
    /// into the link, so it can never receive more.
    pub async fn stream_link(&self, agent_id: Option<&str>, types: Option<&[&str]>, after: Option<&str>) -> Result<Value> {
        let mut body = json!({});
        if let Some(a) = agent_id {
            body["agent_id"] = json!(a);
        }
        if let Some(t) = types {
            body["types"] = json!(t);
        }
        if let Some(a) = after {
            body["after"] = json!(a);
        }
        self.t.request(Method::POST, "/stream", Some(&body), &[], Some(true)).await
    }

    /// Secrets for every computer in the organization.
    pub fn secrets(&self) -> Secrets {
        Secrets { t: self.t.clone(), base: "/secrets".into() }
    }

    /// A month's usage and cost. `month` is YYYY-MM (None: this month); `by` is None, "day" or "computer".
    pub async fn usage(&self, month: Option<&str>, by: Option<&str>) -> Result<Value> {
        self.t.request(Method::GET, "/usage", None, &[("month", month.unwrap_or("").into()), ("by", by.unwrap_or("").into())], None).await
    }

    pub async fn invoices(&self) -> Result<Vec<Value>> {
        let p: Page<Value> = self.t.request(Method::GET, "/invoices", None, &[], None).await?;
        Ok(p.data)
    }

    pub async fn blueprints(&self) -> Result<Vec<Value>> {
        let p: Page<Value> = self.t.request(Method::GET, "/blueprints", None, &[], None).await?;
        Ok(p.data)
    }

    pub async fn blueprint(&self, slug: &str) -> Result<Value> {
        self.t.request(Method::GET, &format!("/blueprints/{}", seg(slug)), None, &[], None).await
    }

    /// Creates or updates a blueprint. A changed init script queues a new image build.
    pub async fn put_blueprint(&self, slug: &str, spec: Value) -> Result<Value> {
        self.t.request(Method::PUT, &format!("/blueprints/{}", seg(slug)), Some(&spec), &[], None).await
    }
}

/// A computer's fields, as the API returns them. Fields this version doesn't know are kept in `extra`.
#[derive(Debug, Clone, Deserialize)]
pub struct ComputerData {
    pub id: String,
    pub agent_id: String,
    /// "working" when a tool ran in the last two minutes, else "idle".
    #[serde(default)]
    pub status: String,
    pub blueprint: Option<String>,
    #[serde(default)]
    pub labels: Vec<String>,
    #[serde(default)]
    pub internet: bool,
    #[serde(default)]
    pub upgrade_available: bool,
    pub storage_bytes: Option<u64>,
    #[serde(default)]
    pub metadata: Value,
    pub mcp_url: Option<String>,
    /// Opens this computer's MCP server and no other.
    pub mcp_key: Option<String>,
    pub rap_url: Option<String>,
    #[serde(default)]
    pub created_at: String,
    #[serde(flatten)]
    pub extra: Map<String, Value>,
}

/// One agent's computer.
#[derive(Clone)]
pub struct Computer {
    t: Transport,
    pub data: ComputerData,
}

/// A computer's files: upload bytes, download them. Upload an image, then hand it to the agent with
/// [`Agent::run_with`].
pub struct Files {
    t: Transport,
    path: String,
}

impl Files {
    /// Writes `data` to `path` on the computer, making folders as needed; up to 25 MB. `{ path, size }`.
    pub async fn upload(&self, path: &str, data: Vec<u8>) -> Result<Value> {
        let out = self.t.bytes(Method::PUT, &self.path, Some(data), &[("path", path.to_string())]).await?;
        serde_json::from_slice(&out).map_err(|e| Error::new(ErrorKind::Api, format!("Unexpected answer from Shoal: {e}")))
    }

    pub async fn download(&self, path: &str) -> Result<Vec<u8>> {
        self.t.bytes(Method::GET, &self.path, None, &[("path", path.to_string())]).await
    }
}

impl std::ops::Deref for Computer {
    type Target = ComputerData;
    fn deref(&self) -> &ComputerData {
        &self.data
    }
}

impl Computer {
    fn new(t: Transport, data: ComputerData) -> Computer {
        Computer { t, data }
    }

    fn path(&self) -> String {
        format!("/computers/{}", seg(&self.data.agent_id))
    }

    /// This computer's secrets. Organization-wide ones show up in list too.
    pub fn secrets(&self) -> Secrets {
        Secrets { t: self.t.clone(), base: format!("{}/secrets", self.path()) }
    }

    /// This computer's files: upload and download.
    pub fn files(&self) -> Files {
        Files { t: self.t.clone(), path: format!("{}/files", self.path()) }
    }

    /// This computer's browser: status, start, stop, live_view, act(action, fields) and shortcuts.
    pub fn browser(&self) -> Browser {
        Browser { t: self.t.clone(), path: format!("{}/browser", self.path()) }
    }

    /// The agent Shoal runs on this computer: its settings, skills and runs.
    pub fn agent(&self) -> Agent {
        Agent::new(self.t.clone(), self.path())
    }

    /// This computer's remote MCP servers, each with its last check. Code mode reaches them with `mcp.tools()` and
    /// `mcp.call()`, whichever agent is connected, and Shoal's agent calls them too.
    pub async fn mcp_servers(&self) -> Result<Vec<Value>> {
        let v: Value = self.t.request(Method::GET, &format!("{}/mcp-servers", self.path()), None, &[], None).await?;
        Ok(v.get("servers").and_then(Value::as_array).cloned().unwrap_or_default())
    }

    /// Replaces them: each `{ name, url, headers, tools }`. Header values may use `{{secret:NAME}}`.
    pub async fn set_mcp_servers(&self, servers: Value) -> Result<Vec<Value>> {
        let body = json!({ "servers": servers });
        let v: Value = self.t.request(Method::PUT, &format!("{}/mcp-servers", self.path()), Some(&body), &[], None).await?;
        Ok(v.get("servers").and_then(Value::as_array).cloned().unwrap_or_default())
    }

    /// This computer's events as they happen.
    pub fn stream(&self, mut options: StreamOptions) -> EventStream {
        options.agent_id = Some(self.data.agent_id.clone());
        EventStream::new(self.t.clone(), options)
    }

    pub async fn refresh(&mut self) -> Result<()> {
        self.data = self.t.request(Method::GET, &self.path(), None, &[], None).await?;
        Ok(())
    }

    /// Changes internet, labels, mail_allow or metadata.
    pub async fn update(&mut self, changes: Value) -> Result<()> {
        self.data = self.t.request(Method::PATCH, &self.path(), Some(&changes), &[], Some(true)).await?;
        Ok(())
    }

    /// Moves a computer to its blueprint's newest image. Files and data stay.
    pub async fn upgrade(&mut self) -> Result<()> {
        self.data = self.t.request(Method::POST, &format!("{}/upgrade", self.path()), None, &[], None).await?;
        Ok(())
    }

    /// Deletes the computer and everything on it. The agent id can be used again afterwards.
    pub async fn delete(self) -> Result<()> {
        let _: Value = self.t.request(Method::DELETE, &self.path(), None, &[], None).await?;
        Ok(())
    }

    /// The computer's MCP server for your agent: `{ url, headers, transport }`.
    pub fn mcp(&self) -> Result<Value> {
        let url = self.data.mcp_url.as_deref().filter(|u| !u.is_empty()).ok_or_else(|| {
            Error::new(ErrorKind::NotAvailable, "This computer isn't serving tools yet. Try again in a moment.")
        })?;
        // The computer's own key opens this computer only; give an agent that, not your API key.
        let key = self.data.mcp_key.clone().unwrap_or_else(|| self.t.0.api_key.clone());
        Ok(json!({ "url": url, "headers": { "Authorization": format!("Bearer {key}") }, "transport": "streamable_http" }))
    }
}

/// Secrets by name. Values go in and are never returned.
pub struct Secrets {
    t: Transport,
    base: String,
}

impl Secrets {
    /// `kind` is "value" or "totp".
    pub async fn set(&self, name: &str, value: &str, kind: &str) -> Result<Value> {
        self.t.request(Method::PUT, &format!("{}/{}", self.base, seg(name)), Some(&json!({ "value": value, "kind": kind })), &[], None).await
    }

    /// The names that can be used.
    pub async fn list(&self) -> Result<Vec<Value>> {
        let p: Page<Value> = self.t.request(Method::GET, &self.base, None, &[], None).await?;
        Ok(p.data)
    }

    pub async fn delete(&self, name: &str) -> Result<()> {
        let _: Value = self.t.request(Method::DELETE, &format!("{}/{}", self.base, seg(name)), None, &[], None).await?;
        Ok(())
    }
}
