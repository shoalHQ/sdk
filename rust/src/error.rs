use serde_json::Value;
use std::fmt;

/// Every error the SDK returns. `kind` says which; `status`, `code` and `body` carry what the API answered.
#[derive(Debug, Clone)]
pub struct Error {
    pub kind: ErrorKind,
    pub message: String,
    pub status: u16,
    pub code: Option<String>,
    pub body: Option<Value>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ErrorKind {
    /// No key, or a revoked one (401, 403).
    Authentication,
    /// The request is wrong (other 4xx).
    InvalidRequest,
    NotFound,
    Conflict,
    /// A setting was refused (422): an MCP header naming an unset secret, the agent off.
    Refused,
    /// Try again shortly (503).
    NotAvailable,
    /// Shoal couldn't be reached.
    Connection,
    /// A callback's signature didn't check out.
    Signature,
    /// A run failed or was cancelled.
    RunFailed,
    /// A run was still going when the wait ended.
    RunTimeout,
    /// Anything else (5xx).
    Api,
}

impl Error {
    pub(crate) fn new(kind: ErrorKind, message: impl Into<String>) -> Self {
        Error { kind, message: message.into(), status: 0, code: None, body: None }
    }

    pub(crate) fn from_response(status: u16, body: Option<Value>) -> Self {
        let err = body.as_ref().and_then(|b| b.get("error"));
        let code = err.and_then(|e| e.get("code")).and_then(Value::as_str).map(String::from);
        let message = err
            .and_then(|e| e.get("message"))
            .and_then(Value::as_str)
            .map(String::from)
            .unwrap_or_else(|| format!("Shoal answered {status}"));
        let kind = match status {
            401 | 403 => ErrorKind::Authentication,
            404 => ErrorKind::NotFound,
            409 => ErrorKind::Conflict,
            422 => ErrorKind::Refused,
            503 => ErrorKind::NotAvailable,
            400..=499 => ErrorKind::InvalidRequest,
            _ => ErrorKind::Api,
        };
        Error { kind, message, status, code, body }
    }

    /// True when trying again won't help: a bad key, a bad request, something that isn't there.
    pub fn is_permanent(&self) -> bool {
        matches!(self.kind, ErrorKind::Authentication | ErrorKind::InvalidRequest | ErrorKind::NotFound)
    }
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for Error {}

pub type Result<T> = std::result::Result<T, Error>;
