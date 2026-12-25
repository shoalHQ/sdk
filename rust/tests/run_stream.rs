use shoal::{Shoal, StreamEvent};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;

/// A tiny server: the first stream runs out with the run going, the second ends on an approval.
async fn serve(targets: Arc<Mutex<Vec<String>>>) -> String {
    let l = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = l.local_addr().unwrap();
    let streams = Arc::new(AtomicUsize::new(0));
    tokio::spawn(async move {
        loop {
            let (mut sock, _) = l.accept().await.unwrap();
            let (targets, streams) = (targets.clone(), streams.clone());
            tokio::spawn(async move {
                let mut buf = vec![0u8; 8192];
                let n = sock.read(&mut buf).await.unwrap();
                let head = String::from_utf8_lossy(&buf[..n]).to_string();
                let target = head.split(' ').nth(1).unwrap_or_default().to_string();
                targets.lock().unwrap().push(format!("{target} {}", head.to_lowercase().contains("accept: text/event-stream")));
                let (kind, body) = if target.contains("/events") {
                    let i = streams.fetch_add(1, Ordering::SeqCst);
                    let b = if i == 0 {
                        ": keep-alive\n\nevent: event\nid: 1\ndata: {\"seq\":1,\"kind\":\"input\"}\n\nevent: delta\r\ndata: {\"thread\":\"main\",\"text\":\"Hel\"}\r\n\r\nevent: delta\ndata: {\"thread\":\"main\",\"text\":\"lo\"}\n\nevent: end\ndata: {\"next\":3}\n\n"
                    } else {
                        "event: event\ndata: {\"seq\":4,\"kind\":\"assistant\",\"text\":\"Hello\"}\n\nevent: event\ndata: {\"seq\":5,\"kind\":\"approval\",\"id\":\"ap1\"}\n\n: hold\n\n"
                    };
                    ("text/event-stream", b.to_string())
                } else if target.contains("/runs/r1") {
                    let state = if streams.load(Ordering::SeqCst) > 1 { "approval" } else { "running" };
                    ("application/json", format!("{{\"id\":\"r1\",\"state\":\"{state}\"}}"))
                } else {
                    ("application/json", "{\"id\":\"cmp_1\",\"agent_id\":\"a1\"}".to_string())
                };
                let res = format!("HTTP/1.1 200 OK\r\nContent-Type: {kind}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len());
                // Two writes, split mid-frame, to check frames are joined across chunks.
                let (a, b) = res.split_at(res.len() - body.len() + body.len().min(20));
                sock.write_all(a.as_bytes()).await.unwrap();
                sock.flush().await.unwrap();
                tokio::time::sleep(std::time::Duration::from_millis(20)).await;
                sock.write_all(b.as_bytes()).await.unwrap();
            });
        }
    });
    format!("http://{addr}/api/v1")
}

#[tokio::test]
async fn stream_text_steps_resume_and_approval() {
    let targets = Arc::new(Mutex::new(Vec::new()));
    let base = serve(targets.clone()).await;
    let shoal = Shoal::builder().api_key("sk_test").base_url(base).max_retries(0).build().unwrap();
    let pc = shoal.computer("a1", serde_json::json!({})).await.unwrap();
    let run = pc.agent().get_run("r1").await.unwrap();
    let mut s = run.stream(0);
    let (mut text, mut kinds) = (String::new(), Vec::new());
    while let Some(e) = s.next().await.unwrap() {
        match e {
            StreamEvent::Text { text: t, .. } => text.push_str(&t),
            StreamEvent::Step { step, .. } => kinds.push(step["kind"].as_str().unwrap().to_string()),
        }
    }
    assert_eq!(text, "Hello");
    assert_eq!(kinds, ["input", "assistant", "approval"]);
    assert_eq!(s.run().state(), "approval");
    let t = targets.lock().unwrap().clone();
    let streams: Vec<_> = t.iter().filter(|x| x.contains("/events")).collect();
    assert!(streams[0].contains("after=0") && streams[0].ends_with("true"), "{streams:?}");
    assert!(streams[1].contains("after=3"), "{streams:?}");
}
