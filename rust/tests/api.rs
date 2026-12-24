//! Against a tiny HTTP stand-in on localhost: requests, errors, runs, approvals and callbacks.
use serde_json::{json, Value};
use shoal::{ErrorKind, Shoal};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;

type Routes = Arc<dyn Fn(&str, &str, &Value) -> (u16, Value) + Send + Sync>;

async fn serve(routes: Routes, calls: Arc<Mutex<Vec<(String, String, Value)>>>) -> String {
    let l = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = l.local_addr().unwrap();
    tokio::spawn(async move {
        loop {
            let (mut s, _) = l.accept().await.unwrap();
            let routes = routes.clone();
            let calls = calls.clone();
            tokio::spawn(async move {
                let mut buf = Vec::new();
                let mut tmp = [0u8; 8192];
                loop {
                    let n = s.read(&mut tmp).await.unwrap_or(0);
                    if n == 0 { return; }
                    buf.extend_from_slice(&tmp[..n]);
                    let text = String::from_utf8_lossy(&buf).to_string();
                    if let Some(end) = text.find("\r\n\r\n") {
                        let len = text[..end].lines().find_map(|l| l.to_ascii_lowercase().strip_prefix("content-length:").map(|v| v.trim().parse::<usize>().unwrap())).unwrap_or(0);
                        if buf.len() < end + 4 + len { continue; }
                        let first = text.lines().next().unwrap().to_string();
                        let mut parts = first.split(' ');
                        let method = parts.next().unwrap().to_string();
                        let path = parts.next().unwrap().split('?').next().unwrap().trim_start_matches("/api/v1").to_string();
                        let body: Value = serde_json::from_slice(&buf[end + 4..end + 4 + len]).unwrap_or(Value::Null);
                        calls.lock().unwrap().push((method.clone(), path.clone(), body.clone()));
                        let (status, out) = routes(&method, &path, &body);
                        let out = out.to_string();
                        let res = format!("HTTP/1.1 {status} X\r\ncontent-type: application/json\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{out}", out.len());
                        s.write_all(res.as_bytes()).await.unwrap();
                        return;
                    }
                }
            });
        }
    });
    format!("http://{addr}/api/v1")
}

fn client(base: &str) -> Shoal {
    Shoal::builder().api_key("sk_test").base_url(base).max_retries(0).build().unwrap()
}

#[tokio::test]
async fn computers_agent_runs() {
    let calls = Arc::new(Mutex::new(Vec::new()));
    let polls = Arc::new(Mutex::new(0));
    let p = polls.clone();
    let base = serve(
        Arc::new(move |m, path, _b| match (m, path) {
            ("POST", "/computers") => (201, json!({ "id": "cmp_1", "agent_id": "a1", "status": "idle" })),
            ("GET", "/computers/missing") => (404, json!({ "error": { "code": "not_found", "message": "nope" } })),
            ("PUT", "/computers/a1/mcp-servers") => (200, json!({ "servers": [{ "name": "crm", "status": "Ready" }] })),
            ("POST", "/computers/a1/runs") => (201, json!({ "id": "r1", "state": "queued" })),
            ("GET", "/computers/a1/runs/r1") => {
                let mut n = p.lock().unwrap();
                *n += 1;
                match *n {
                    1 => (200, json!({ "id": "r1", "state": "approval", "approvals": [{ "id": "ap1" }] })),
                    _ => (200, json!({ "id": "r1", "state": "waiting", "answer": "42" })),
                }
            }
            ("POST", "/computers/a1/runs/r1/approvals/ap1") => (200, json!({ "id": "r1", "state": "running" })),
            ("POST", "/computers/a1/runs/r2") => (200, json!({})),
            ("POST", "/computers/a1/runs/r3") => (201, json!({ "id": "r3", "state": "queued" })),
            ("POST", "/computers/a1/runs/r3/questions/q1") => {
                if matches!(_b["answer"].as_str(), Some("red" | "blue")) {
                    (200, json!({ "id": "r3", "state": "waiting", "answer": "blue" }))
                } else {
                    (422, json!({ "error": { "code": "refused", "message": "not one of the choices" } }))
                }
            }
            ("GET", "/computers/a1/runs/r3") => (200, json!({ "id": "r3", "state": "question", "questions": [{ "id": "q1", "question": "Which colour?", "choices": ["red", "blue"] }] })),
            ("GET", "/computers/a1/runs/r2") => (200, json!({ "id": "r2", "state": "failed", "error": "model key rejected" })),
            ("POST", "/computers/a1/agent/x") => (200, json!({})),
            _ => (422, json!({ "error": { "code": "refused", "message": "agent is off" } })),
        }),
        calls.clone(),
    )
    .await;
    let s = client(&base);
    let pc = s.computer("a1", json!({ "blueprint": "books" })).await.unwrap();
    assert_eq!(pc.agent_id, "a1");
    assert_eq!(calls.lock().unwrap()[0].2["blueprint"], "books");
    assert_eq!(s.get_computer("missing").await.err().unwrap().kind, ErrorKind::NotFound);
    assert_eq!(pc.mcp().err().unwrap().kind, ErrorKind::NotAvailable);

    let servers = pc.set_mcp_servers(json!([{ "name": "crm", "url": "https://crm.test/mcp", "headers": { "Authorization": "Bearer {{secret:CRM}}" } }])).await.unwrap();
    assert_eq!(servers[0]["status"], "Ready");
    assert_eq!(calls.lock().unwrap().last().unwrap().2["servers"][0]["headers"]["Authorization"], "Bearer {{secret:CRM}}");

    let agent = pc.agent();

    let mut run = agent.run("What is 6 x 7?").await.unwrap();
    run.wait(Duration::from_secs(5), Duration::from_millis(1)).await.unwrap();
    assert_eq!(run.state(), "approval");
    run.approve(None, None).await.unwrap();
    assert_eq!(calls.lock().unwrap().last().unwrap().2["decision"], "approve");
    run.wait(Duration::from_secs(5), Duration::from_millis(1)).await.unwrap();
    assert_eq!(run.answer(), Some("42"));

    let mut failed = agent.get_run("r2").await.unwrap();
    let e = failed.wait(Duration::from_secs(5), Duration::from_millis(1)).await.err().unwrap();
    assert_eq!(e.kind, ErrorKind::RunFailed);
    assert!(e.message.contains("model key rejected"));
    assert_eq!(agent.skills().await.err().unwrap().kind, ErrorKind::Refused);

    let mut asked = agent.get_run("r3").await.unwrap();
    asked.wait(Duration::from_secs(5), Duration::from_millis(1)).await.unwrap();
    assert_eq!(asked.state(), "question");
    assert_eq!(asked.questions()[0]["choices"][1], "blue");
    assert_eq!(asked.reply(Some("q1"), "green").await.err().unwrap().kind, ErrorKind::Refused);
    asked.reply(None, "blue").await.unwrap();
    assert_eq!(asked.answer(), Some("blue"));
    assert_eq!(shoal::APP_EVENTS.len(), 6);
}

#[test]
fn callbacks() {
    use hmac::{Hmac, Mac};
    let body = r#"{"id":"evt_1","type":"mail.received","agent_id":"a1","created_at":"2026-12-14T00:00:00Z","data":{"x":1}}"#;
    let sign = |ts: u128, secret: &str| {
        let mut m = Hmac::<sha2::Sha256>::new_from_slice(secret.as_bytes()).unwrap();
        m.update(format!("{ts}.{body}").as_bytes());
        format!("t={ts},v1={}", hex::encode(m.finalize().into_bytes()))
    };
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_millis();
    let five = Duration::from_secs(300);
    assert_eq!(shoal::verify_callback(body, Some(&sign(now, "whsec_test")), "whsec_test", five).unwrap().kind, "mail.received");
    for bad in [Some(sign(now, "whsec_other")), Some(sign(now - 600_000, "whsec_test")), None, Some("nonsense".into())] {
        assert_eq!(shoal::verify_callback(body, bad.as_deref(), "whsec_test", five).err().unwrap().kind, ErrorKind::Signature);
    }
}

#[tokio::test]
async fn run_as_conversation() {
    let calls = Arc::new(Mutex::new(Vec::new()));
    let msgs = json!([
        { "id": "r1:1", "run": "r1", "seq": 1, "from": "person", "type": "message", "text": "Book a table" },
        { "id": "r1:4", "run": "r1", "seq": 4, "from": "agent", "type": "question", "text": "Which time?",
          "question": { "id": "q1", "choices": ["7 pm", "8:30 pm"], "state": "answered", "answer": "8:30 pm" } }
    ]);
    let m = msgs.clone();
    let base = serve(
        Arc::new(move |method, path, _b| match (method, path) {
            ("POST", "/computers") => (201, json!({ "id": "cmp_1", "agent_id": "a1", "status": "idle" })),
            ("POST", "/computers/a1/runs") => (201, json!({ "id": "r2", "state": "waiting" })),
            ("GET", "/computers/a1/runs/r2/messages") => (200, json!({ "run": { "id": "r2" }, "messages": [m[0].clone()] })),
            ("GET", "/computers/a1/runs/r2/conversation") => (200, json!({ "runs": [{ "id": "r1" }, { "id": "r2" }], "messages": m.clone(), "more": false })),
            _ => (404, json!({ "error": { "code": "not_found", "message": "no route" } })),
        }),
        calls.clone(),
    )
    .await;
    let pc = client(&base).computer("a1", json!({})).await.unwrap();
    let run = pc.agent().run("Book a table").await.unwrap();
    assert_eq!(run.messages().await.unwrap()[0]["from"], "person");
    let convo = run.conversation().await.unwrap();
    assert_eq!(convo["runs"].as_array().unwrap().len(), 2);
    assert_eq!(convo["messages"][1]["question"]["answer"], "8:30 pm");
    assert_eq!(calls.lock().unwrap().last().unwrap().1, "/computers/a1/runs/r2/conversation");
}

#[tokio::test]
async fn files_and_runs_with_files() {
    let calls = Arc::new(Mutex::new(Vec::new()));
    let base = serve(
        Arc::new(|m, path, _b| match (m, path) {
            ("POST", "/computers") => (201, json!({ "id": "cmp_1", "agent_id": "a1", "status": "idle" })),
            ("PUT", "/computers/a1/files") => (201, json!({ "path": "uploads/r.png", "size": 3 })),
            ("POST", "/computers/a1/runs") => (201, json!({ "id": "r1", "state": "queued" })),
            ("POST", "/computers/a1/runs/r1/messages") => (200, json!({ "id": "r1", "state": "running" })),
            _ => (404, json!({ "error": { "code": "not_found", "message": "no route" } })),
        }),
        calls.clone(),
    )
    .await;
    let pc = client(&base).computer("a1", json!({})).await.unwrap();
    assert_eq!(pc.files().upload("uploads/r.png", b"png".to_vec()).await.unwrap()["size"], 3);
    let mut run = pc.agent().run_with("What is this?", &["uploads/r.png"]).await.unwrap();
    assert_eq!(calls.lock().unwrap().last().unwrap().2, json!({ "input": "What is this?", "files": ["uploads/r.png"] }));
    run.message_with("", &["uploads/b.png"]).await.unwrap();
    assert_eq!(calls.lock().unwrap().last().unwrap().2, json!({ "input": "", "files": ["uploads/b.png"] }));
}
