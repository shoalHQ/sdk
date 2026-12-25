use crate::error::{Error, ErrorKind, Result};
use reqwest::Method;
use serde::de::DeserializeOwned;
use serde_json::Value;
use std::sync::Arc;
use std::time::Duration;

pub const VERSION: &str = env!("CARGO_PKG_VERSION");
pub const DEFAULT_BASE_URL: &str = "https://dev.useshoal.com/api/v1";

pub(crate) struct Inner {
    pub(crate) api_key: String,
    base: String,
    http: reqwest::Client,
    max_retries: u32,
}

/// Sends requests, retrying the ones that are safe to repeat. Cheap to clone.
#[derive(Clone)]
pub(crate) struct Transport(pub(crate) Arc<Inner>);

impl Transport {
    pub(crate) async fn request<T: DeserializeOwned>(
        &self,
        method: Method,
        path: &str,
        body: Option<&Value>,
        query: &[(&str, String)],
        retry: Option<bool>,
    ) -> Result<T> {
        self.request_within(method, path, body, query, retry, None).await
    }

    /// A request whose timeout replaces the client's when `within` is set: a browser action may wait on the page.
    pub(crate) async fn request_within<T: DeserializeOwned>(
        &self,
        method: Method,
        path: &str,
        body: Option<&Value>,
        query: &[(&str, String)],
        retry: Option<bool>,
        within: Option<Duration>,
    ) -> Result<T> {
        let safe = retry.unwrap_or(matches!(method, Method::GET | Method::PUT | Method::DELETE));
        let attempts = if safe { self.0.max_retries + 1 } else { 1 };
        let url = format!("{}{}", self.0.base, path);
        let query: Vec<&(&str, String)> = query.iter().filter(|(_, v)| !v.is_empty()).collect();
        let mut attempt = 0;
        loop {
            let mut req = self
                .0
                .http
                .request(method.clone(), &url)
                .query(&query)
                .bearer_auth(&self.0.api_key)
                .header("User-Agent", format!("shoal-rust/{VERSION}"));
            if let Some(b) = body {
                req = req.json(b);
            }
            if let Some(t) = within {
                req = req.timeout(t);
            }
            let res = match req.send().await {
                Ok(r) => r,
                Err(e) => {
                    attempt += 1;
                    if attempt < attempts {
                        pause(attempt).await;
                        continue;
                    }
                    return Err(Error::new(ErrorKind::Connection, format!("Couldn't reach Shoal: {e}")));
                }
            };
            let status = res.status().as_u16();
            if matches!(status, 429 | 500 | 502 | 504) && attempt + 1 < attempts {
                attempt += 1;
                pause(attempt).await;
                continue;
            }
            let text = res.text().await.unwrap_or_default();
            let parsed: Option<Value> = if text.is_empty() { None } else { serde_json::from_str(&text).ok() };
            if status >= 400 {
                return Err(Error::from_response(status, parsed));
            }
            return serde_json::from_value(parsed.unwrap_or(Value::Null))
                .map_err(|e| Error::new(ErrorKind::Api, format!("Unexpected answer from Shoal: {e}")));
        }
    }
}

impl Transport {
    /// A request whose body, when given, is bytes rather than JSON, answering the body's bytes: for files.
    pub(crate) async fn bytes(&self, method: Method, path: &str, body: Option<Vec<u8>>, query: &[(&str, String)]) -> Result<Vec<u8>> {
        let attempts = self.0.max_retries + 1;
        let url = format!("{}{}", self.0.base, path);
        let mut attempt = 0;
        loop {
            let mut req = self
                .0
                .http
                .request(method.clone(), &url)
                .query(query)
                .bearer_auth(&self.0.api_key)
                .header("User-Agent", format!("shoal-rust/{VERSION}"));
            if let Some(b) = &body {
                req = req.header("Content-Type", "application/octet-stream").body(b.clone());
            }
            let res = match req.send().await {
                Ok(r) => r,
                Err(e) => {
                    attempt += 1;
                    if attempt < attempts {
                        pause(attempt).await;
                        continue;
                    }
                    return Err(Error::new(ErrorKind::Connection, format!("Couldn't reach Shoal: {e}")));
                }
            };
            let status = res.status().as_u16();
            if matches!(status, 429 | 500 | 502 | 504) && attempt + 1 < attempts {
                attempt += 1;
                pause(attempt).await;
                continue;
            }
            let data = res.bytes().await.map(|b| b.to_vec()).unwrap_or_default();
            if status >= 400 {
                return Err(Error::from_response(status, serde_json::from_slice(&data).ok()));
            }
            return Ok(data);
        }
    }
}

impl Transport {
    /// Opens a server-sent event stream. The answer's body is read by the caller, chunk by chunk.
    pub(crate) async fn sse(&self, path: &str, after: u64) -> Result<reqwest::Response> {
        let res = self
            .0
            .http
            .get(format!("{}{}", self.0.base, path))
            .query(&[("after", after.to_string())])
            .bearer_auth(&self.0.api_key)
            .header("User-Agent", format!("shoal-rust/{VERSION}"))
            .header("Accept", "text/event-stream")
            .header("Last-Event-ID", after.to_string())
            // The client's timeout covers the whole answer; the server ends a stream within ten minutes.
            .timeout(Duration::from_secs(15 * 60))
            .send()
            .await
            .map_err(|e| Error::new(ErrorKind::Connection, format!("Couldn't reach Shoal: {e}")))?;
        let status = res.status().as_u16();
        if status >= 400 {
            let text = res.text().await.unwrap_or_default();
            return Err(Error::from_response(status, serde_json::from_str(&text).ok()));
        }
        Ok(res)
    }
}

/// One frame's event and data, or None for a frame of comments only.
pub(crate) fn sse_frame(raw: &str) -> Option<(String, String)> {
    let mut event = "message".to_string();
    let mut data: Vec<&str> = Vec::new();
    for line in raw.split('\n') {
        if line.is_empty() || line.starts_with(':') {
            continue;
        }
        let (name, value) = line.split_once(':').unwrap_or((line, ""));
        let value = value.strip_prefix(' ').unwrap_or(value);
        match name {
            "event" => event = value.to_string(),
            "data" => data.push(value),
            _ => {}
        }
    }
    if data.is_empty() && event == "message" {
        None
    } else {
        Some((event, data.join("\n")))
    }
}

async fn pause(attempt: u32) {
    let ms = (500u64 << attempt.min(4)).min(8000) as f64 * (0.5 + rand::random::<f64>() / 2.0);
    tokio::time::sleep(Duration::from_millis(ms as u64)).await;
}

pub(crate) fn seg(s: &str) -> String {
    urlencoding::encode(s).into_owned()
}

/// Builds a [`Shoal`](crate::Shoal) client; every setting has a default.
pub struct Builder {
    api_key: Option<String>,
    base_url: Option<String>,
    timeout: Duration,
    max_retries: u32,
    http: Option<reqwest::Client>,
}

impl Default for Builder {
    fn default() -> Self {
        Builder { api_key: None, base_url: None, timeout: Duration::from_secs(30), max_retries: 2, http: None }
    }
}

impl Builder {
    /// Defaults to the SHOAL_API_KEY environment variable.
    pub fn api_key(mut self, key: impl Into<String>) -> Self {
        self.api_key = Some(key.into());
        self
    }
    /// Defaults to SHOAL_BASE_URL, then Shoal's API.
    pub fn base_url(mut self, url: impl Into<String>) -> Self {
        self.base_url = Some(url.into());
        self
    }
    pub fn timeout(mut self, d: Duration) -> Self {
        self.timeout = d;
        self
    }
    /// Retries for requests that are safe to repeat. Default 2.
    pub fn max_retries(mut self, n: u32) -> Self {
        self.max_retries = n;
        self
    }
    pub fn http_client(mut self, c: reqwest::Client) -> Self {
        self.http = Some(c);
        self
    }

    pub fn build(self) -> Result<crate::Shoal> {
        let key = self.api_key.or_else(|| std::env::var("SHOAL_API_KEY").ok()).filter(|k| !k.is_empty()).ok_or_else(|| {
            Error::new(
                ErrorKind::Authentication,
                "Pass api_key or set SHOAL_API_KEY. Create a key in the dashboard under Settings → API keys.",
            )
        })?;
        let base = self
            .base_url
            .or_else(|| std::env::var("SHOAL_BASE_URL").ok())
            .unwrap_or_else(|| DEFAULT_BASE_URL.to_string())
            .trim_end_matches('/')
            .to_string();
        let http = match self.http {
            Some(h) => h,
            None => reqwest::Client::builder()
                .timeout(self.timeout)
                .build()
                .map_err(|e| Error::new(ErrorKind::Connection, e.to_string()))?,
        };
        Ok(crate::Shoal::from_transport(Transport(Arc::new(Inner { api_key: key, base, http, max_retries: self.max_retries }))))
    }
}
