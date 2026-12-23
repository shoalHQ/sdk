"""Runs one SDK's live-event test against a fresh stand-in server.

    python3 testserver/drive.py <command...>

The command gets SHOAL_TEST_STREAM_URL (the API base) and SHOAL_TEST_CONTROL (the server's root, for
/test/publish and /test/close) and prints events it receives as lines `got <type> <data.n>`; the driver
publishes, drops the connection once, and checks every event arrived exactly once, in order.
"""

import json
import subprocess
import sys
import time
import urllib.request
import os

here = os.path.dirname(os.path.abspath(__file__))
srv = subprocess.Popen([sys.executable, os.path.join(here, "server.py")], stdout=subprocess.PIPE, text=True)
base = srv.stdout.readline().strip()
root = base.rsplit("/api/v1", 1)[0]


def post(path, body=None):
    r = urllib.request.Request(root + path, data=json.dumps(body).encode(), method="POST", headers={"content-type": "application/json"})
    return json.load(urllib.request.urlopen(r))


env = dict(os.environ, SHOAL_TEST_STREAM_URL=base, SHOAL_TEST_CONTROL=root, SHOAL_API_KEY="sk_test")
p = subprocess.Popen(sys.argv[1:], env=env, stdout=subprocess.PIPE, stderr=sys.stderr, text=True)
ok = True
try:
    # Build tools may print first; the client says "ready" once it is connected.
    while True:
        line = p.stdout.readline()
        if not line:
            raise SystemExit("FAIL the client ended before it said ready")
        if line.strip() == "ready":
            break
    post("/test/publish", [{"type": "agent.said", "data": {"n": 1}}, {"type": "agent.said", "agent_id": "a2", "data": {"n": 99}}])
    post("/test/publish", [{"type": "agent.question", "data": {"n": 2}}])
    time.sleep(0.5)
    post("/test/close")
    # Sent while it is away: only the replay can bring it.
    post("/test/publish?quiet=1", [{"type": "agent.sent", "data": {"n": 3}}])
    deadline = time.time() + 20
    post_after_reconnect = False
    lines = []
    while time.time() < deadline and len(lines) < 4:
        line = p.stdout.readline().strip()
        if not line:
            break
        if line.startswith("got "):
            lines.append(line)
            if len(lines) == 3 and not post_after_reconnect:
                post_after_reconnect = True
                post("/test/publish", [{"type": "agent.answered", "data": {"n": 4}}])
    want = ["got agent.said 1", "got agent.question 2", "got agent.sent 3", "got agent.answered 4"]
    if lines != want:
        ok = False
        print("FAIL live events:", lines, "wanted", want)
    else:
        print("live events: all four arrived once, in order, across a reconnect")
finally:
    p.kill()
    srv.kill()
sys.exit(0 if ok else 1)
