from __future__ import annotations

import asyncio
import base64
import json as _json
import os
import random
from dataclasses import dataclass, field
from typing import Any, AsyncGenerator, AsyncIterator, Literal
from urllib.parse import quote

import httpx

from ._agent import Agent
from ._stream import EventStream
from ._errors import APIConnectionError, NotAvailableError, ShoalError, error_for

__all__ = ["Shoal", "Computer", "Secret", "McpServer"]

DEFAULT_BASE_URL = "https://dev.useshoal.com/api/v1"
VERSION = "0.3.10"


_UNSET: Any = object()


def _clean(d: dict[str, Any]) -> dict[str, Any]:
    return {k: v for k, v in d.items() if v is not _UNSET and v is not None}


class _Transport:
    def __init__(self, api_key: str, base_url: str, timeout: float, max_retries: int, http: httpx.AsyncClient | None):
        self.api_key = api_key
        self.base_url = base_url.rstrip("/")
        self.max_retries = max_retries
        self._own = http is None
        self.http = http or httpx.AsyncClient(timeout=timeout)

    async def request(self, method: str, path: str, *, json: Any = None, params: dict[str, Any] | None = None, retry: bool | None = None,
                      content: bytes | None = None, raw: bool = False, timeout: float | None = None) -> Any:
        """
        `content` sends bytes as the body; `raw` returns the answer's bytes instead of parsing JSON; `timeout` replaces
        the client's for this request (a browser action may wait on the page).
        """
        # Reads, PUT and DELETE are safe to repeat, and so is getting a computer (it creates at most one).
        retry = method in ("GET", "PUT", "DELETE") if retry is None else retry
        attempts = self.max_retries + 1 if retry else 1
        headers = {"authorization": f"Bearer {self.api_key}", "user-agent": f"shoal-python/{VERSION}"}
        if content is not None:
            headers["content-type"] = "application/octet-stream"
        params = {k: v for k, v in (params or {}).items() if v is not None}
        for attempt in range(attempts):
            try:
                extra: dict[str, Any] = {"timeout": timeout} if timeout is not None else {}
                res = await self.http.request(method, self.base_url + path, json=json, params=params, headers=headers, content=content, **extra)
            except httpx.HTTPError as e:
                if attempt + 1 < attempts:
                    await asyncio.sleep(_backoff(attempt))
                    continue
                raise APIConnectionError(f"Couldn't reach Shoal: {e}") from e
            if res.status_code in (429, 500, 502, 504) and attempt + 1 < attempts:
                await asyncio.sleep(_backoff(attempt))
                continue
            if res.status_code == 204:
                return None
            if raw and res.status_code < 400:
                return res.content
            try:
                body = res.json()
            except ValueError:
                body = res.text
            if res.status_code >= 400:
                raise error_for(res.status_code, body)
            return body
        raise ShoalError("unreachable")  # pragma: no cover

    async def sse(self, path: str, *, after: int = 0) -> AsyncGenerator[tuple[str, str], None]:
        """A server-sent event stream: (event, data) for each frame. Comments are skipped."""
        headers = {"authorization": f"Bearer {self.api_key}", "user-agent": f"shoal-python/{VERSION}",
                   "accept": "text/event-stream", "last-event-id": str(after)}
        try:
            async with self.http.stream("GET", self.base_url + path, params={"after": after}, headers=headers,
                                        timeout=httpx.Timeout(30.0, read=None)) as res:
                if res.status_code >= 400:
                    raw = await res.aread()
                    try:
                        body: Any = _json.loads(raw)
                    except ValueError:
                        body = raw.decode(errors="replace")
                    raise error_for(res.status_code, body)
                event, data = "message", []
                async for line in res.aiter_lines():
                    if line == "":
                        if data or event != "message":
                            yield event, "\n".join(data)
                        event, data = "message", []
                    elif line.startswith(":"):
                        continue
                    else:
                        name, _, value = line.partition(":")
                        value = value[1:] if value.startswith(" ") else value
                        if name == "event":
                            event = value
                        elif name == "data":
                            data.append(value)
                if data:
                    yield event, "\n".join(data)
        except httpx.HTTPError as e:
            raise APIConnectionError(f"Couldn't reach Shoal: {e}") from e

    async def close(self) -> None:
        if self._own:
            await self.http.aclose()


def _backoff(attempt: int) -> float:
    return min(8.0, 0.5 * 2**attempt) * (0.5 + random.random() / 2)


@dataclass
class McpServer:
    """Where the computer serves its tools over MCP. Pass these to your agent framework's MCP client."""

    url: str
    headers: dict[str, str]

    def as_dict(self) -> dict[str, Any]:
        return {"url": self.url, "headers": dict(self.headers), "transport": "streamable_http"}


@dataclass
class Secret:
    name: str
    kind: str
    scope: Literal["computer", "organization"]
    updated_at: str | None


class Secrets:
    """Secrets by name. Values go in and are never returned."""

    def __init__(self, t: _Transport, base: str):
        self._t = t
        self._base = base

    async def set(self, name: str, value: str, *, kind: Literal["value", "totp"] = "value") -> Secret:
        return Secret(**await self._t.request("PUT", f"{self._base}/{quote(name, safe='')}", json={"value": value, "kind": kind}))

    async def list(self) -> list[Secret]:
        return [Secret(**s) for s in (await self._t.request("GET", self._base))["data"]]

    async def delete(self, name: str) -> None:
        await self._t.request("DELETE", f"{self._base}/{quote(name, safe='')}")


class Files:
    """A computer's files: upload bytes, download them. Upload an image, then hand it to the agent with run(files=...)."""

    def __init__(self, t: _Transport, path: str):
        self._t = t
        self._path = path

    async def upload(self, path: str, data: bytes) -> dict[str, Any]:
        """Write `data` to `path` on the computer, making folders as needed; up to 25 MB. Returns {path, size}."""
        return await self._t.request("PUT", self._path, params={"path": path}, content=bytes(data))

    async def download(self, path: str) -> bytes:
        return await self._t.request("GET", self._path, params={"path": path}, raw=True)


# Just above the longest wait an action may hold for on the computer (wait_for, ask_human).
_ACTION_TIMEOUT = 130.0


class Browser:
    """
    A computer's browser, driven from your code: the same actions Shoal's agent has. Name an element by ``ref``
    (from snapshot), ``text``, or ``x`` and ``y``. A stopped browser starts for an action.
    """

    def __init__(self, t: _Transport, path: str):
        self._t = t
        self._path = path

    async def status(self) -> dict[str, Any]:
        """{state, tabs, controller ("agent" or "person"), running_since, last_active_at, ...}."""
        return await self._t.request("GET", self._path)

    async def start(self) -> dict[str, Any]:
        return await self._t.request("POST", f"{self._path}/start", json={})

    async def stop(self) -> dict[str, Any]:
        return await self._t.request("POST", f"{self._path}/stop", json={})

    async def live_view(self, mode: Literal["view", "control"] = "view", *, viewport: dict[str, Any] | None = None) -> dict[str, Any]:
        """
        A page a person can open or embed for 10 minutes, to watch or to take control: {url, socket_url, token, mode,
        expires_at, viewport, restarted}. viewport ({width, height, mobile?, touch?, scale?}) sets the browser's window,
        a phone's with mobile, and restarts the browser when it changes.
        """
        body: dict[str, Any] = {"mode": mode}
        if viewport is not None:
            body["viewport"] = viewport
        return await self._t.request("POST", f"{self._path}/live_view", json=body)

    async def act(self, action: str, **fields: Any) -> dict[str, Any]:
        """One action, such as act("click", text="Sign in"), answered as the browser gives it."""
        return await self._t.request("POST", f"{self._path}/actions", json={"action": action, **fields}, timeout=_ACTION_TIMEOUT)

    async def goto(self, url: str, **fields: Any) -> dict[str, Any]:
        return await self.act("navigate", url=url, **fields)

    async def snapshot(self, **fields: Any) -> dict[str, Any]:
        """The page as text, each control with a ref to act on."""
        return await self.act("snapshot", **fields)

    async def click(self, **target: Any) -> dict[str, Any]:
        return await self.act("click", **target)

    async def type(self, value: str, *, submit: bool = False, **target: Any) -> dict[str, Any]:
        return await self.act("type", value=value, submit=submit, **target)

    async def read_text(self, **fields: Any) -> dict[str, Any]:
        return await self.act("read_text", **fields)

    async def tabs(self) -> dict[str, Any]:
        return await self.act("tabs")

    async def screenshot(self, *, full: bool = False, format: Literal["png", "jpeg"] = "png") -> bytes:
        """The page as an image's bytes."""
        r = await self.act("screenshot", full=full, format=format)
        return base64.b64decode(r.get("data") or "")


class McpServers:
    """A computer's remote MCP servers: list() them, each with its last check, or set() the whole list."""

    def __init__(self, t: _Transport, path: str):
        self._t = t
        self._path = path

    async def list(self) -> list[dict[str, Any]]:
        return (await self._t.request("GET", self._path))["servers"]

    async def set(self, servers: list[dict[str, Any]]) -> list[dict[str, Any]]:
        """Replace the whole list. Shoal checks each server before answering."""
        return (await self._t.request("PUT", self._path, json={"servers": list(servers)}))["servers"]


@dataclass
class Computer:
    """One agent's computer. Get it with `await shoal.computer(agent_id)`."""

    id: str
    agent_id: str
    status: str  # "working" when the agent used a tool in the last two minutes, else "idle"
    last_active_at: str | None
    blueprint: str
    image_version: int | None
    upgrade_available: bool
    labels: list[str]
    internet: bool
    mail_allow: list[str] | None  # who its mail may go to, besides people who wrote and the team
    storage_bytes: int
    metadata: dict[str, Any]
    mcp_url: str | None
    rap_url: str | None
    created_at: str | None
    last_run_at: str | None
    mcp_key: str | None = None  # opens this computer's MCP server and no other
    callback_url: str | None = None  # its own callback; None means the org default
    addresses: dict[str, str | None] | None = None  # publish_url, endpoint_url, mail: filled by get()
    _t: _Transport = field(repr=False, compare=False, default=None)  # type: ignore[assignment]

    @classmethod
    def _from(cls, t: _Transport, d: dict[str, Any]) -> "Computer":
        known = {k: d.get(k) for k in cls.__dataclass_fields__ if not k.startswith("_")}
        return cls(**known, _t=t)

    @property
    def _path(self) -> str:
        return f"/computers/{quote(self.agent_id, safe='')}"

    @property
    def agent(self) -> Agent:
        """The agent Shoal runs on this computer: its settings, skills and runs."""
        return Agent(self._t, self._path)

    @property
    def files(self) -> Files:
        """This computer's files: upload(path, data) and download(path)."""
        return Files(self._t, f"{self._path}/files")

    @property
    def browser(self) -> Browser:
        """This computer's browser: status(), start(), stop(), live_view(), act(action, ...) and shortcuts."""
        return Browser(self._t, f"{self._path}/browser")

    @property
    def mcp_servers(self) -> "McpServers":
        """
        Remote MCP servers this computer can call. Code mode reaches them with mcp.tools() and mcp.call(), whichever
        agent is connected, and Shoal's agent calls them too. Header values may use {{secret:NAME}}.
        """
        return McpServers(self._t, f"{self._path}/mcp-servers")

    def stream(self, *, types: list[str] | None = None, after: str | None = None, on_connect: Any = None) -> EventStream:
        """This computer's events as they happen: see Shoal.stream."""
        return EventStream(self._t, agent_id=self.agent_id, types=types, after=after, on_connect=on_connect)

    @property
    def secrets(self) -> Secrets:
        """This computer's secrets. Organization-wide ones show up in list() too."""
        return Secrets(self._t, f"{self._path}/secrets")

    def _load(self, d: dict[str, Any]) -> "Computer":
        fresh = Computer._from(self._t, d)
        for k in self.__dataclass_fields__:
            if not k.startswith("_"):
                setattr(self, k, getattr(fresh, k))
        return self

    async def refresh(self) -> "Computer":
        return self._load(await self._t.request("GET", self._path))

    async def update(
        self,
        *,
        internet: bool | None = None,
        metadata: dict[str, Any] | None = None,
    ) -> "Computer":
        """Change settings: outbound internet and metadata."""
        body = _clean({"internet": internet, "metadata": metadata})
        return self._load(await self._t.request("PATCH", self._path, json=body, retry=True))

    async def upgrade(self) -> "Computer":
        """Move a computer to its blueprint's newest image. Files and data stay."""
        return self._load(await self._t.request("POST", f"{self._path}/upgrade"))

    async def delete(self) -> None:
        """Delete the computer and everything on it. The agent id can be used again afterwards."""
        await self._t.request("DELETE", self._path)

    def mcp(self) -> McpServer:
        """The computer's MCP server, to hand its tools to your agent."""
        if not self.mcp_url:
            raise NotAvailableError("This computer isn't serving tools yet. Try again in a moment.", status=503, code="not_available")
        # The computer's own key opens this computer only; give an agent that, not your API key.
        return McpServer(self.mcp_url, {"authorization": f"Bearer {self.mcp_key or self._t.api_key}"})


class Blueprints:
    def __init__(self, t: _Transport):
        self._t = t

    async def list(self) -> list[dict[str, Any]]:
        return (await self._t.request("GET", "/blueprints"))["data"]

    async def get(self, slug: str) -> dict[str, Any]:
        return await self._t.request("GET", f"/blueprints/{quote(slug, safe='')}")

    async def put(
        self,
        slug: str,
        *,
        init_script: str | None = None,
        description: str | None = None,
        tools: list[str] | None = None,
        internet: bool | None = None,
        secret_names: list[str] | None = None,
        note: str | None = None,
    ) -> dict[str, Any]:
        """Create or update a blueprint. A changed init script queues a new image build."""
        body = _clean(
            {
                "init_script": init_script,
                "description": description,
                "tools": tools,
                "internet": internet,
                "secret_names": secret_names,
                "note": note,
            }
        )
        return await self._t.request("PUT", f"/blueprints/{quote(slug, safe='')}", json=body)


class Shoal:
    """
    The Shoal API.

        shoal = Shoal()                      # reads SHOAL_API_KEY
        pc = await shoal.computer("agent-0042", blueprint="bookkeeper")
    """

    def __init__(
        self,
        api_key: str | None = None,
        *,
        base_url: str | None = None,
        timeout: float = 30.0,
        max_retries: int = 2,
        http_client: httpx.AsyncClient | None = None,
    ):
        key = api_key or os.environ.get("SHOAL_API_KEY")
        if not key:
            raise ShoalError("Pass api_key or set SHOAL_API_KEY. Create a key in the dashboard under Settings → API keys.")
        base = base_url or os.environ.get("SHOAL_BASE_URL") or DEFAULT_BASE_URL
        self._t = _Transport(key, base, timeout, max_retries, http_client)
        self.secrets = Secrets(self._t, "/secrets")
        """Organization-wide secrets: every computer can use them."""
        self.blueprints = Blueprints(self._t)

    async def __aenter__(self) -> "Shoal":
        return self

    async def __aexit__(self, *exc: Any) -> None:
        await self.close()

    async def close(self) -> None:
        await self._t.close()

    async def computer(
        self,
        agent_id: str,
        *,
        blueprint: str | None = None,
        labels: list[str] | None = None,
        internet: bool | None = None,
        metadata: dict[str, Any] | None = None,
    ) -> Computer:
        """
        The computer for this agent id. The first call creates it, with these options; every later call
        returns the same computer unchanged. Use `computer.update()` to change it.
        """
        body = _clean(
            {
                "agent_id": agent_id,
                "blueprint": blueprint,
                "labels": labels,
                "internet": internet,
                "metadata": metadata,
            }
        )
        return Computer._from(self._t, await self._t.request("POST", "/computers", json=body, retry=True))

    async def get_computer(self, agent_id: str) -> Computer:
        """The computer for this agent id, without creating one. Raises NotFoundError."""
        return Computer._from(self._t, await self._t.request("GET", f"/computers/{quote(agent_id, safe='')}"))

    async def computers(self, *, label: str | None = None, page_size: int = 100) -> AsyncIterator[Computer]:
        """Every computer, in agent id order; with `label`, only those that carry it."""
        after = ""
        while True:
            page = await self._t.request("GET", "/computers", params={"label": label, "limit": page_size, "after": after or None})
            for d in page["data"]:
                yield Computer._from(self._t, d)
            if not page["next"]:
                return
            after = page["next"]

    async def events(self, *, agent_id: str | None = None, type: str | None = None, limit: int | None = None, page_size: int = 100) -> AsyncIterator[dict[str, Any]]:
        """Events, newest first. Stops after `limit` events if given."""
        before = None
        seen = 0
        while True:
            page = await self._t.request("GET", "/events", params={"agent_id": agent_id, "type": type, "before": before, "limit": page_size})
            for e in page["data"]:
                yield e
                seen += 1
                if limit is not None and seen >= limit:
                    return
            if not page["next"]:
                return
            before = page["next"]

    def stream(
        self,
        *,
        agent_id: str | None = None,
        types: list[str] | None = None,
        after: str | None = None,
        on_connect: Any = None,
    ) -> EventStream:
        """Events as they happen, over a WebSocket the SDK keeps open and reconnects.

        ``types`` names event types (``"mail.received"``) or families (``"agent.*"``); ``after`` an event id to
        start after, for a stream that picks up where an earlier one stopped. ``on_connect`` is called each time
        the connection is (re)made.
        """
        return EventStream(self._t, agent_id=agent_id, types=types, after=after, on_connect=on_connect)

    async def computer_session(self, agent_id: str, *, ttl_secs: int = 3600) -> dict[str, Any]:
        """A short-lived token for one computer, to hand to an app: it can use the computer's MCP server, drive its agent and open its live events, and nothing else in the organization.

        Returns ``{token, expires_at, agent_id, mcp_url}``. ``ttl_secs`` is 60 to 86400; rotating the computer's MCP key
        ends every session.
        """
        return await self._t.request("POST", f"/computers/{quote(agent_id, safe='')}/sessions", json={"ttl_secs": ttl_secs})

    async def stream_link(self, *, agent_id: str | None = None, types: list[str] | None = None, after: str | None = None) -> dict[str, Any]:
        """A connect link for live events, good for one minute, to hand to an app or browser: ``{url, expires_at}``.

        The app opens it with the mobile or browser SDK and never sees your key. The agent and types are signed into
        the link, so it can never receive more.
        """
        body: dict[str, Any] = {k: v for k, v in {"agent_id": agent_id, "types": types, "after": after}.items() if v}
        return await self._t.request("POST", "/stream", json=body, retry=True)

    async def usage(self, month: str | None = None, *, by: Literal["day", "computer"] | None = None) -> dict[str, Any]:
        """A month's usage and cost (YYYY-MM; the current month by default)."""
        return await self._t.request("GET", "/usage", params={"month": month, "by": by})

    async def invoices(self) -> list[dict[str, Any]]:
        return (await self._t.request("GET", "/invoices"))["data"]
