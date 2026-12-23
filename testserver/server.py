"""A stand-in Shoal for the SDKs' live-event tests. It speaks the same protocol as the real server.

    python3 testserver/server.py            # prints the base URL, then serves until stopped

HTTP (one port):
    POST /api/v1/stream      a connect link, as the real API answers it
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


class Http(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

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
        if u.path == "/api/v1/stream":
            if not (self.headers.get("authorization") or "").startswith("Bearer sk_"):
                return self.answer(401, {"error": {"code": "unauthorized", "message": "bad key"}})
            body = body or {}
            ticket = secrets.token_hex(16)
            TICKETS[ticket] = (time.time() + 60, {"agent_id": body.get("agent_id"), "types": body.get("types")}, body.get("after"))
            return self.answer(201, {"url": f"ws://127.0.0.1:{WS_PORT}/connect?ticket={ticket}", "expires_at": "soon"})
        if u.path == "/test/publish":
            out = []
            for e in body:
                ev = {
                    "id": "evt_" + secrets.token_hex(8),
                    "type": e["type"],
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
