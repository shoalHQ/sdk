from __future__ import annotations

import hashlib
import hmac
import json
import time
from dataclasses import dataclass
from typing import Any

from ._errors import SignatureError

__all__ = ["Event", "verify_callback"]


@dataclass
class Event:
    """A callback from Shoal: something happened on one of your agents' computers."""

    id: str
    type: str
    org: str
    agent_id: str | None
    created_at: str
    data: dict[str, Any]


def verify_callback(body: bytes | str, signature: str | None, secret: str, *, tolerance: int = 300) -> Event:
    """
    Check a callback really came from Shoal, then parse it.

    `body` is the raw request body (before any JSON parsing), `signature` the Shoal-Signature header and
    `secret` your callback signing secret (whsec_…) from Settings → Callback. Calls older than `tolerance`
    seconds are refused, so a captured call can't be replayed later. Raises SignatureError.
    """
    raw = body.encode() if isinstance(body, str) else body
    if not signature:
        raise SignatureError("No Shoal-Signature header")
    parts = dict(p.split("=", 1) for p in signature.split(",") if "=" in p)
    t, v1 = parts.get("t"), parts.get("v1")
    if not t or not v1 or not t.isdigit():
        raise SignatureError("Malformed Shoal-Signature header")
    expected = hmac.new(secret.encode(), t.encode() + b"." + raw, hashlib.sha256).hexdigest()
    if not hmac.compare_digest(expected, v1):
        raise SignatureError("Signature doesn't match. Check you're using this organization's signing secret and the raw body.")
    if tolerance and abs(time.time() * 1000 - int(t)) > tolerance * 1000:
        raise SignatureError("Callback is too old")
    d = json.loads(raw)
    return Event(id=d["id"], type=d["type"], org=d["org"], agent_id=d.get("agent_id"), created_at=d["created_at"], data=d.get("data") or {})
