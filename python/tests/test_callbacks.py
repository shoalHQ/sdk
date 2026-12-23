import hashlib
import hmac
import json
import time

import pytest

from shoal import SignatureError, verify_callback

SECRET = "whsec_test"
BODY = json.dumps({"id": "evt_1", "type": "mail.received", "org": "acme", "agent_id": "a1", "created_at": "2026-12-14T00:00:00Z", "data": {"x": 1}})


def sign(body: str, t: int | None = None, secret: str = SECRET) -> str:
    t = t or int(time.time() * 1000)
    return f"t={t},v1={hmac.new(secret.encode(), f'{t}.{body}'.encode(), hashlib.sha256).hexdigest()}"


def test_valid():
    e = verify_callback(BODY.encode(), sign(BODY), SECRET)
    assert e.type == "mail.received" and e.agent_id == "a1" and e.data == {"x": 1}


def test_wrong_secret():
    with pytest.raises(SignatureError):
        verify_callback(BODY, sign(BODY, secret="whsec_other"), SECRET)


def test_tampered_body():
    with pytest.raises(SignatureError):
        verify_callback(BODY.replace("a1", "a2"), sign(BODY), SECRET)


def test_too_old():
    with pytest.raises(SignatureError):
        verify_callback(BODY, sign(BODY, t=int(time.time() * 1000) - 600_000), SECRET)


def test_missing_header():
    with pytest.raises(SignatureError):
        verify_callback(BODY, None, SECRET)
