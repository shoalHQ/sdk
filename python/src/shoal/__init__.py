"""Shoal: give each of your agents its own computer."""

from ._agent import APP_EVENTS, Agent, AgentSettings, Approval, Question, RemoteMCPServer, Run, RunFailedError, RunTimeoutError, Skill, StreamEvent
from ._callbacks import Event, verify_callback
from ._client import VERSION as __version__
from ._client import Browser, Computer, McpServer, Secret, Shoal
from ._stream import EventStream
from ._errors import (
    APIConnectionError,
    AuthenticationError,
    ConflictError,
    InvalidRequestError,
    NotAvailableError,
    NotFoundError,
    RefusedError,
    ShoalError,
    SignatureError,
)

__all__ = [
    "Shoal",
    "Browser",
    "Computer",
    "Secret",
    "McpServer",
    "Agent",
    "AgentSettings",
    "Run",
    "StreamEvent",
    "APP_EVENTS",
    "Approval",
    "Question",
    "RemoteMCPServer",
    "Skill",
    "RunFailedError",
    "RunTimeoutError",
    "Event",
    "EventStream",
    "verify_callback",
    "ShoalError",
    "AuthenticationError",
    "InvalidRequestError",
    "NotFoundError",
    "ConflictError",
    "RefusedError",
    "NotAvailableError",
    "APIConnectionError",
    "SignatureError",
    "__version__",
]
