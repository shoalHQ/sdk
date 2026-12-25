//! A computer's browser, driven from your code: the same actions Shoal's agent has. Name an element by `ref` (from
//! [`Browser::snapshot`]), `text`, or `x` and `y`. A stopped browser starts for an action.

use crate::client::Transport;
use crate::{Error, ErrorKind, Result};
use base64::Engine;
use reqwest::Method;
use serde_json::{json, Map, Value};
use std::time::Duration;

/// Just above the longest wait an action may hold for on the computer (`wait_for`, `ask_human`).
const ACTION_TIMEOUT: Duration = Duration::from_secs(130);

/// A computer's browser. Get it with [`crate::Computer::browser`].
pub struct Browser {
    pub(crate) t: Transport,
    pub(crate) path: String,
}

impl Browser {
    /// `{state, tabs, controller ("agent" or "person"), running_since, last_active_at, ...}`.
    pub async fn status(&self) -> Result<Value> {
        self.t.request(Method::GET, &self.path, None, &[], None).await
    }

    pub async fn start(&self) -> Result<Value> {
        self.t.request(Method::POST, &format!("{}/start", self.path), Some(&json!({})), &[], None).await
    }

    pub async fn stop(&self) -> Result<Value> {
        self.t.request(Method::POST, &format!("{}/stop", self.path), Some(&json!({})), &[], None).await
    }

    /// A page a person can open or embed for 10 minutes, to watch (`"view"`) or take control (`"control"`):
    /// `{url, socket_url, token, mode, expires_at, viewport, restarted}`.
    pub async fn live_view(&self, mode: &str) -> Result<Value> {
        self.live_view_with(mode, None).await
    }

    /// The same, setting the browser's window (`{width, height, mobile?, touch?, scale?}`); a new viewport restarts it.
    pub async fn live_view_with(&self, mode: &str, viewport: Option<Value>) -> Result<Value> {
        let mut body = json!({ "mode": mode });
        if let Some(v) = viewport {
            body["viewport"] = v;
        }
        self.t.request(Method::POST, &format!("{}/live_view", self.path), Some(&body), &[], None).await
    }

    /// One action, such as `act("click", json!({"text": "Sign in"}))`, answered as the browser gives it.
    pub async fn act(&self, action: &str, fields: Value) -> Result<Value> {
        let mut body = match fields {
            Value::Object(m) => m,
            _ => Map::new(),
        };
        body.insert("action".into(), Value::String(action.into()));
        let body = Value::Object(body);
        self.t.request_within(Method::POST, &format!("{}/actions", self.path), Some(&body), &[], Some(false), Some(ACTION_TIMEOUT)).await
    }

    pub async fn goto(&self, url: &str) -> Result<Value> {
        self.act("navigate", json!({ "url": url })).await
    }

    /// The page as text, each control with a ref to act on.
    pub async fn snapshot(&self) -> Result<Value> {
        self.act("snapshot", json!({})).await
    }

    pub async fn click(&self, target: Value) -> Result<Value> {
        self.act("click", target).await
    }

    pub async fn r#type(&self, value: &str, target: Value) -> Result<Value> {
        let mut f = match target {
            Value::Object(m) => m,
            _ => Map::new(),
        };
        f.insert("value".into(), Value::String(value.into()));
        self.act("type", Value::Object(f)).await
    }

    pub async fn read_text(&self, fields: Value) -> Result<Value> {
        self.act("read_text", fields).await
    }

    pub async fn tabs(&self) -> Result<Value> {
        self.act("tabs", json!({})).await
    }

    /// The page as an image's bytes; `full` takes the whole page.
    pub async fn screenshot(&self, full: bool) -> Result<Vec<u8>> {
        let r = self.act("screenshot", json!({ "full": full, "format": "png" })).await?;
        let data = r.get("data").and_then(Value::as_str).unwrap_or_default();
        base64::engine::general_purpose::STANDARD
            .decode(data)
            .map_err(|e| Error::new(ErrorKind::Api, format!("Unexpected screenshot from Shoal: {e}")))
    }
}
