use crate::error::{Error, ErrorKind, Result};
use crate::Event;
use hmac::{Hmac, Mac};
use sha2::Sha256;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

/// Checks a callback really came from Shoal, then parses it. `body` is the raw request body, `signature` the
/// Shoal-Signature header, `secret` your callback signing secret (whsec_...) from Settings → Callback. Calls
/// older than `tolerance` (five minutes is usual) are refused.
pub fn verify_callback(body: &str, signature: Option<&str>, secret: &str, tolerance: Duration) -> Result<Event> {
    let bad = |m: &str| Error::new(ErrorKind::Signature, m);
    let sig = signature.filter(|s| !s.is_empty()).ok_or_else(|| bad("No Shoal-Signature header"))?;
    let (mut t, mut v1) = (None, None);
    for part in sig.split(',') {
        match part.split_once('=') {
            Some(("t", v)) => t = Some(v),
            Some(("v1", v)) => v1 = Some(v),
            _ => {}
        }
    }
    let t = t.filter(|t| !t.is_empty() && t.bytes().all(|b| b.is_ascii_digit())).ok_or_else(|| bad("Malformed Shoal-Signature header"))?;
    let got = v1.and_then(|v| hex::decode(v).ok()).ok_or_else(|| bad("Malformed Shoal-Signature header"))?;
    let mut mac = Hmac::<Sha256>::new_from_slice(secret.as_bytes()).map_err(|_| bad("Bad signing secret"))?;
    mac.update(format!("{t}.{body}").as_bytes());
    // verify_slice compares in constant time.
    mac.verify_slice(&got)
        .map_err(|_| bad("Signature doesn't match. Check you're using this organization's signing secret and the raw body."))?;
    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_millis() as i128;
    let sent: i128 = t.parse().map_err(|_| bad("Malformed Shoal-Signature header"))?;
    if (now - sent).abs() > tolerance.as_millis() as i128 {
        return Err(bad("Callback is too old"));
    }
    serde_json::from_str(body).map_err(|e| bad(&format!("Callback body isn't an event: {e}")))
}
