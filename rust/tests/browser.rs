use serde_json::json;
use shoal::Shoal;
use std::sync::{Arc, Mutex};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;

#[tokio::test]
async fn browser_status_actions_and_screenshot() {
    let l = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = l.local_addr().unwrap();
    let seen = Arc::new(Mutex::new(Vec::<String>::new()));
    let s2 = seen.clone();
    tokio::spawn(async move {
        loop {
            let (mut sock, _) = l.accept().await.unwrap();
            let seen = s2.clone();
            tokio::spawn(async move {
                let mut buf = vec![0u8; 16384];
                let n = sock.read(&mut buf).await.unwrap();
                let req = String::from_utf8_lossy(&buf[..n]).to_string();
                let target = req.split(' ').nth(1).unwrap_or_default().to_string();
                seen.lock().unwrap().push(req.clone());
                let (status, body) = if target.ends_with("/browser") {
                    (200, r#"{"state":"running","tabs":1,"controller":"agent"}"#.to_string())
                } else if target.ends_with("/browser/actions") && req.contains("\"screenshot\"") {
                    (200, r#"{"format":"png","data":"UE5HIQ==","bytes":8}"#.to_string())
                } else if target.ends_with("/browser/actions") && req.contains("\"e9\"") {
                    (409, r#"{"error":{"code":"stale_ref","message":"ref e9 is gone"}}"#.to_string())
                } else if target.ends_with("/browser/actions") {
                    (200, r#"{"ok":true}"#.to_string())
                } else {
                    (200, r#"{"id":"cmp_1","agent_id":"a1"}"#.to_string())
                };
                let res = format!("HTTP/1.1 {status} X\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len());
                sock.write_all(res.as_bytes()).await.unwrap();
            });
        }
    });
    let shoal = Shoal::builder().api_key("sk_test").base_url(format!("http://{addr}/api/v1")).max_retries(0).build().unwrap();
    let pc = shoal.computer("a1", json!({})).await.unwrap();
    let b = pc.browser();
    assert_eq!(b.status().await.unwrap()["controller"], "agent");
    b.goto("https://example.com").await.unwrap();
    assert_eq!(b.screenshot(false).await.unwrap(), b"PNG!");
    let e = b.click(json!({"ref": "e9"})).await.unwrap_err();
    assert!(e.to_string().contains("gone"), "{e}");
    let s = seen.lock().unwrap();
    assert!(s.iter().any(|r| r.contains(r#""action":"navigate""#) && r.contains("example.com")), "{s:?}");
}
