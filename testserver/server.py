"""A stand-in Shoal for the SDKs' live-event tests. It speaks the same protocol as the real server.

    python3 testserver/server.py            # prints the base URL, then serves until stopped

HTTP (one port):
    POST /api/v1/stream      a connect link, as the real API answers it (an API key, or a computer session)
    POST /api/v1/computers/{agent}/sessions     a computer session (API key only)
    POST /api/v1/computers/{agent}/runs, GET …/runs/{id}   a run that answers "ok" (key or that computer's session)
    POST /test/publish       [{type, agent_id, data}] -> recorded, then sent to matching connections
                              (?quiet=1 records without sending, so only a replay delivers it)
    POST /test/close         every connection is asked to reconnect (close code 1012)
WebSocket (another port): the connect link.

Needs `pip install websockets`.
"""

import asyncio
import json
import os
import secrets
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

import websockets
from websockets.asyncio.server import serve

EVENTS: list = []  # every event, oldest first
SESSIONS: dict = {}  # token -> agent id
TICKETS: dict = {}  # ticket -> (expires, filter, after)
CONNS: set = set()
LOOP: asyncio.AbstractEventLoop
WS_PORT = 0


def matches(f, e):
    if f.get("agent_id") and f["agent_id"] != e["agent_id"]:
        return False
    types = f.get("types")
    if not types:
        return True
    return any(t == e["type"] or (t.endswith(".*") and e["type"].startswith(t[:-1])) for t in types)


async def send_all(events):
    for ws in list(CONNS):
        for e in events:
            if matches(ws.filter, e):
                try:
                    await ws.send(json.dumps({"op": "event", "event": e}))
                except websockets.ConnectionClosed:
                    pass


async def close_all():
    for ws in list(CONNS):
        await ws.close(1012, "reconnect")


async def handler(ws):
    q = parse_qs(urlparse(ws.request.path).query)
    t = TICKETS.pop(q.get("ticket", [""])[0], None)
    if not t or t[0] < time.time():
        await ws.close(4001, "unauthorized")
        return
    ws.filter = t[1]
    after = t[2]
    if after:
        ids = [e["id"] for e in EVENTS]
        if after in ids:
            for e in EVENTS[ids.index(after) + 1 :]:
                if matches(ws.filter, e):
                    await ws.send(json.dumps({"op": "event", "event": e}))
    await ws.send(json.dumps({"op": "hello", "org": "org_test", "filter": ws.filter}))
    CONNS.add(ws)
    try:
        async for msg in ws:
            if msg == "ping":
                await ws.send("pong")
                continue
            m = json.loads(msg)
            if m.get("op") == "ping":
                await ws.send(json.dumps({"op": "pong"}))
            elif m.get("op") == "filter":
                ws.filter = {"agent_id": m.get("agent_id"), "types": m.get("types")}
                await ws.send(json.dumps({"op": "filter", "filter": ws.filter}))
    except websockets.ConnectionClosed:
        pass
    finally:
        CONNS.discard(ws)


def root_of(h):
    return f"http://127.0.0.1:{h.server.server_address[1]}"


class Http(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_GET(self):
        u = urlparse(self.path)
        auth = (self.headers.get("authorization") or "").removeprefix("Bearer ")
        parts = u.path.split("/")
        if u.path.startswith("/api/v1/computers/") and len(parts) == 7 and parts[5] == "runs":
            if not (auth.startswith("sk_") or SESSIONS.get(auth) == parts[4]):
                return self.answer(403, {"error": {"code": "forbidden", "message": "no"}})
            return self.answer(200, {"id": parts[6], "state": "waiting", "answer": "ok"})
        self.answer(404, {"error": {"code": "not_found", "message": "no route"}})

    def answer(self, status, body):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("content-type", "application/json")
        self.send_header("content-length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        u = urlparse(self.path)
        n = int(self.headers.get("content-length") or 0)
        body = json.loads(self.rfile.read(n) or b"null")
        auth = (self.headers.get("authorization") or "").removeprefix("Bearer ")
        session_agent = SESSIONS.get(auth)
        keyed = auth.startswith("sk_")
        parts = u.path.split("/")  # ['', 'api', 'v1', 'computers', agent, ...]
        if u.path.startswith("/api/v1/computers/") and len(parts) >= 6:
            agent = parts[4]
            if parts[5] == "sessions":
                if not keyed:
                    return self.answer(403, {"error": {"code": "forbidden", "message": "API key only"}})
                token = "cs_" + secrets.token_hex(12)
                SESSIONS[token] = agent
                exp = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() + 3600))
                return self.answer(201, {"token": token, "expires_at": exp, "agent_id": agent, "mcp_url": f"{root_of(self)}/api/v1/computers/{agent}/mcp"})
            if parts[5] == "runs":
                if not (keyed or session_agent == agent):
                    return self.answer(401 if not session_agent else 403, {"error": {"code": "unauthorized", "message": "no"}})
                return self.answer(201, {"id": "r1", "state": "queued"})
        if u.path == "/api/v1/stream":
            if not (keyed or session_agent):
                return self.answer(401, {"error": {"code": "unauthorized", "message": "bad key"}})
            body = body or {}
            if session_agent:
                body["agent_id"] = session_agent  # a session only ever sees its own computer
            ticket = secrets.token_hex(16)
            TICKETS[ticket] = (time.time() + 60, {"agent_id": body.get("agent_id"), "types": body.get("types")}, body.get("after"))
            return self.answer(201, {"url": f"ws://127.0.0.1:{WS_PORT}/connect?ticket={ticket}", "expires_at": "soon"})
        if u.path == "/test/publish":
            out = []
            for e in body:
                ev = {
                    "id": "evt_" + secrets.token_hex(8),
                    "type": e["type"],
                    "org": "test-org",
                    "agent_id": e.get("agent_id", "a1"),
                    "created_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                    "data": e.get("data", {}),
                }
                EVENTS.append(ev)
                out.append(ev)
            if parse_qs(u.query).get("quiet") != ["1"]:
                asyncio.run_coroutine_threadsafe(send_all(out), LOOP).result()
            return self.answer(200, out)
        if u.path == "/test/close":
            asyncio.run_coroutine_threadsafe(close_all(), LOOP).result()
            return self.answer(200, {})
        self.answer(404, {"error": {"code": "not_found", "message": "no route"}})


async def main():
    global LOOP, WS_PORT
    LOOP = asyncio.get_running_loop()
    async with serve(handler, "127.0.0.1", 0) as srv:
        WS_PORT = srv.sockets[0].getsockname()[1]
        http = ThreadingHTTPServer(("127.0.0.1", int(os.environ.get("PORT", "0"))), Http)
        threading.Thread(target=http.serve_forever, daemon=True).start()
        print(f"http://127.0.0.1:{http.server_address[1]}/api/v1", flush=True)
        await asyncio.Future()


if __name__ == "__main__":
    asyncio.run(main())
