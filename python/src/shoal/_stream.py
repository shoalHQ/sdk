from __future__ import annotations

import asyncio
import json
import random
from collections import deque
from typing import TYPE_CHECKING, Any, Awaitable, Callable, Sequence

from ._errors import AuthenticationError, InvalidRequestError, NotFoundError, ShoalError

if TYPE_CHECKING:
    from ._client import _Transport

PING_EVERY = 30.0  # the server answers the text "ping" with "pong"
IDLE_LIMIT = 75.0  # no message for this long: the connection is gone, make a new one
SEEN_MAX = 1000  # a reconnect replays from the last event, so a few can come twice


class EventStream:
    """Your organization's events as they happen, over one WebSocket that the SDK keeps open.

        async with shoal.stream(types=["mail.received", "agent.*"]) as events:
            async for event in events:
                print(event["type"], event["agent_id"], event["data"])

    A dropped connection is made again, picking up after the last event received, so nothing is missed and
    nothing comes twice. Each event is ``{id, type, agent_id, created_at, data}``, as ``shoal.events()`` gives them.
    """

    def __init__(
        self,
        t: "_Transport",
        *,
        agent_id: str | None = None,
        types: Sequence[str] | None = None,
        after: str | None = None,
        on_connect: Callable[[], Awaitable[None] | None] | None = None,
    ):
        self._t = t
        self._agent_id = agent_id
        self._types = list(types) if types else None
        self.last_event_id = after
        self._on_connect = on_connect
        self._ws: Any = None
        self._pinger: asyncio.Task | None = None
        self._seen: deque[str] = deque(maxlen=SEEN_MAX)
        self._seen_set: set[str] = set()
        self._closed = False
        self._backoff = 0.5

    async def __aenter__(self) -> "EventStream":
        return self

    async def __aexit__(self, *exc: Any) -> None:
        await self.close()

    def __aiter__(self) -> "EventStream":
        return self

    async def __anext__(self) -> dict[str, Any]:
        while True:
            if self._closed:
                raise StopAsyncIteration
            if self._ws is None:
                await self._connect()
                continue
            try:
                raw = await asyncio.wait_for(self._ws.recv(), IDLE_LIMIT)
            except Exception:
                # Closed by the server (a deploy asks everyone back), the network, or silence: connect again.
                await self._drop()
                if self._closed:
                    raise StopAsyncIteration
                await self._sleep()
                continue
            if raw == "pong":
                continue
            try:
                m = json.loads(raw)
            except ValueError:
                continue
            op = m.get("op")
            if op == "hello":
                self._backoff = 0.5
                if self._on_connect:
                    r = self._on_connect()
                    if asyncio.iscoroutine(r):
                        await r
            elif op == "event":
                e = m.get("event") or {}
                eid = e.get("id")
                if not eid or eid in self._seen_set:
                    continue
                if len(self._seen) == self._seen.maxlen:
                    self._seen_set.discard(self._seen[0])
                self._seen.append(eid)
                self._seen_set.add(eid)
                self.last_event_id = eid
                return e

    async def set_filter(self, *, agent_id: str | None = None, types: Sequence[str] | None = None) -> None:
        """Changes what this stream receives, now and after any reconnect."""
        self._agent_id = agent_id
        self._types = list(types) if types else None
        if self._ws is not None:
            try:
                await self._ws.send(json.dumps({"op": "filter", "agent_id": agent_id, "types": self._types}))
            except Exception:
                pass  # the reconnect sends the new filter

    async def close(self) -> None:
        self._closed = True
        await self._drop()

    async def _connect(self) -> None:
        body: dict[str, Any] = {}
        if self._agent_id:
            body["agent_id"] = self._agent_id
        if self._types:
            body["types"] = self._types
        if self.last_event_id:
            body["after"] = self.last_event_id
        try:
            link = await self._t.request("POST", "/stream", json=body, retry=True)
        except (AuthenticationError, InvalidRequestError, NotFoundError):
            raise  # a bad key or filter doesn't get better by trying again
        except ShoalError:
            await self._sleep()
            return
        try:
            from websockets.asyncio.client import connect
        except ImportError as e:  # pragma: no cover
            raise ShoalError("Live events need the websockets package: pip install 'useshoal[stream]'") from e
        try:
            self._ws = await connect(link["url"], ping_interval=None, max_size=2**22, open_timeout=15)
        except Exception:
            self._ws = None
            await self._sleep()
            return
        self._pinger = asyncio.create_task(self._ping(self._ws))

    async def _ping(self, ws: Any) -> None:
        try:
            while True:
                await asyncio.sleep(PING_EVERY)
                await ws.send("ping")
        except Exception:
            pass

    async def _drop(self) -> None:
        if self._pinger:
            self._pinger.cancel()
            self._pinger = None
        ws, self._ws = self._ws, None
        if ws is not None:
            try:
                await ws.close()
            except Exception:
                pass

    async def _sleep(self) -> None:
        await asyncio.sleep(self._backoff * (0.5 + random.random() / 2))
        self._backoff = min(self._backoff * 2, 30.0)
