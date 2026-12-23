from __future__ import annotations

from typing import Any


class ShoalError(Exception):
    """An error from the Shoal API, or from talking to it."""

    def __init__(self, message: str, *, status: int | None = None, code: str | None = None, body: Any = None):
        super().__init__(message)
        self.message = message
        self.status = status
        self.code = code
        self.body = body

    def __repr__(self) -> str:
        return f"{type(self).__name__}(status={self.status!r}, code={self.code!r}, message={self.message!r})"


class AuthenticationError(ShoalError):
    """The API key is missing, wrong or revoked (401)."""


class InvalidRequestError(ShoalError):
    """Something in the request isn't valid (400)."""


class NotFoundError(ShoalError):
    """The computer, blueprint, secret or path doesn't exist (404)."""


class ConflictError(ShoalError):
    """The request clashes with the computer's state, for example upgrading while it runs (409)."""


class RefusedError(ShoalError):
    """Shoal or the computer refused the change, for example a run while the agent is off (422)."""


class NotAvailableError(ShoalError):
    """Shoal can't do this right now (503). Safe to try again later."""


class APIConnectionError(ShoalError):
    """Shoal couldn't be reached."""


class SignatureError(ShoalError):
    """A callback's signature didn't match, or it was too old."""


_BY_STATUS = {400: InvalidRequestError, 401: AuthenticationError, 404: NotFoundError, 409: ConflictError, 422: RefusedError, 503: NotAvailableError}


def error_for(status: int, body: Any) -> ShoalError:
    err = body.get("error") if isinstance(body, dict) else None
    code = err.get("code") if isinstance(err, dict) else None
    message = err.get("message") if isinstance(err, dict) else None
    cls = _BY_STATUS.get(status, ShoalError)
    return cls(message or f"Shoal answered {status}", status=status, code=code, body=body)
