"""The agent API through the SDK, against a stand-in server (no network)."""

import json

import httpx
import pytest

from shoal import RefusedError, RunFailedError, Shoal


def server(routes):
    calls = []

    def handle(req: httpx.Request) -> httpx.Response:
        if not req.content:
            body = None
        elif req.headers.get("content-type") == "application/octet-stream":
            body = req.content
        else:
            body = json.loads(req.content)
        calls.append((req.method, req.url.path, dict(req.url.params), body))
        for (m, p), answer in routes.items():
            if m == req.method and req.url.path == "/api/v1" + p:
                status, out = answer(body, req) if callable(answer) else answer
                return httpx.Response(status, json=out)
        return httpx.Response(404, json={"error": {"code": "not_found", "message": "no route"}})

    return handle, calls


PC = {"id": "cmp_1", "agent_id": "a1", "status": "idle", "blueprint": "default", "labels": [], "internet": False,
      "storage_bytes": 0, "metadata": {}}


async def make(routes):
    handle, calls = server({("POST", "/computers"): (200, PC), **routes})
    shoal = Shoal("sk_test", base_url="https://x.test/api/v1", http_client=httpx.AsyncClient(transport=httpx.MockTransport(handle)), max_retries=0)
    return shoal, await shoal.computer("a1"), calls


async def test_configure_and_skills_and_mcp():
    out = {"enabled": True, "settings": {"provider": "openai", "model": "m"}, "mcp_servers": []}
    shoal, pc, calls = await make({
        ("PUT", "/computers/a1/agent"): (200, out),
        ("PATCH", "/computers/a1/agent"): (200, out),
        ("PUT", "/computers/a1/agent/skills"): lambda b, r: (200, {"skills": b["skills"]}),
        ("PUT", "/computers/a1/agent/mcp"): lambda b, r: (200, {"servers": [{**b["servers"][0], "status": "Ready"}]}),
    })
    await pc.agent.configure(provider="openai", model="m", wake_on=["mail"])
    assert calls[-1][3] == {"provider": "openai", "model": "m", "wake_on": ["mail"]}
    await pc.agent.update(effort="high")
    assert calls[-1][:2] == ("PATCH", "/api/v1/computers/a1/agent") and calls[-1][3] == {"effort": "high"}
    skills = await pc.agent.skills.set([{"name": "style", "content": "Be brief", "always": True}])
    assert skills[0]["name"] == "style"
    servers = await pc.agent.mcp_servers.set([{"name": "crm", "url": "https://crm.test/mcp", "headers": {"Authorization": "Bearer {{secret:CRM}}"}}])
    assert servers[0]["status"] == "Ready"
    assert calls[-1][3]["servers"][0]["headers"]["Authorization"] == "Bearer {{secret:CRM}}"
    await shoal.close()


async def test_run_wait_and_events_and_approval():
    states = iter(["running", "approval", "waiting"])

    def get_run(b, r):
        st = next(states)
        return 200, {"id": "r1", "state": st, "answer": "42" if st == "waiting" else None,
                     "approvals": [{"id": "ap1", "tool": "browser", "action": None, "args": None, "expires_at": None}] if st == "approval" else []}

    shoal, pc, calls = await make({
        ("POST", "/computers/a1/runs"): (201, {"id": "r1", "state": "queued"}),
        ("GET", "/computers/a1/runs/r1"): get_run,
        ("POST", "/computers/a1/runs/r1/approvals/ap1"): (200, {"id": "r1", "state": "running"}),
        ("GET", "/computers/a1/runs/r1/events"): lambda b, r: (200, {"events": [{"seq": 1, "kind": "assistant", "text": "hi"}] if r.url.params["after"] == "0" else [], "next": 1}),
    })
    run = await pc.agent.run("What is 6 x 7?")
    assert calls[-1][3] == {"input": "What is 6 x 7?"}
    await run.wait(poll=0)
    assert run.state == "approval" and run.approvals[0].tool == "browser"
    await run.approve()
    assert calls[-1][3] == {"decision": "approve"}
    await run.wait(poll=0)
    assert run.answer == "42"
    steps = [e async for e in run.events(follow=False)]
    assert steps[0]["text"] == "hi"
    await shoal.close()


async def test_failures_raise():
    shoal, pc, _ = await make({
        ("POST", "/computers/a1/runs"): (422, {"error": {"code": "refused", "message": "agent is off"}}),
        ("GET", "/computers/a1/runs/r2"): (200, {"id": "r2", "state": "failed", "error": "model key rejected"}),
    })
    with pytest.raises(RefusedError):
        await pc.agent.run("hi")
    run = await pc.agent.get_run("r2")
    with pytest.raises(RunFailedError, match="model key rejected"):
        await run.wait(poll=0)
    await shoal.close()


async def test_question_and_reply():
    states = iter(["running", "question", "waiting"])

    def get_run(b, r):
        st = next(states)
        return 200, {"id": "r1", "state": st, "answer": "blue" if st == "waiting" else None,
                     "questions": [{"id": "q1", "question": "Which colour?", "choices": ["red", "blue"], "expires_at": None}] if st == "question" else []}

    shoal, pc, calls = await make({
        ("POST", "/computers/a1/runs"): (201, {"id": "r1", "state": "queued"}),
        ("GET", "/computers/a1/runs/r1"): get_run,
        ("POST", "/computers/a1/runs/r1/questions/q1"): lambda b, r: (200, {"id": "r1", "state": "running"}) if b["answer"] in ("red", "blue")
        else (422, {"error": {"code": "refused", "message": "not one of the choices"}}),
    })
    run = await pc.agent.run("Ask me a colour")
    await run.wait(poll=0)
    assert run.state == "question" and run.questions[0].choices == ["red", "blue"]
    with pytest.raises(RefusedError):
        await run.reply("q1", "green")
    await run.reply(None, "blue")
    assert calls[-1][1] == "/api/v1/computers/a1/runs/r1/questions/q1" and calls[-1][3] == {"answer": "blue"}
    await run.wait(poll=0)
    assert run.answer == "blue"
    await shoal.close()


async def test_messages_and_conversation():
    msgs = [
        {"id": "r1:1", "run": "r1", "seq": 1, "at": None, "from": "person", "type": "message", "text": "Book a table"},
        {"id": "r1:4", "run": "r1", "seq": 4, "at": None, "from": "agent", "type": "question", "text": "Which time?",
         "question": {"id": "q1", "choices": ["7 pm", "8:30 pm"], "state": "answered", "answer": "8:30 pm"}},
    ]
    shoal, pc, calls = await make({
        ("POST", "/computers/a1/runs"): (201, {"id": "r2", "state": "waiting"}),
        ("GET", "/computers/a1/runs/r2/messages"): (200, {"run": {"id": "r2"}, "messages": msgs[:1]}),
        ("GET", "/computers/a1/runs/r2/conversation"): (200, {"runs": [{"id": "r1"}, {"id": "r2"}], "messages": msgs, "more": False}),
    })
    run = await pc.agent.run("Book a table")
    assert (await run.messages())[0]["from"] == "person"
    convo = await run.conversation()
    assert [r["id"] for r in convo["runs"]] == ["r1", "r2"] and convo["messages"][1]["question"]["answer"] == "8:30 pm"
    assert calls[-1][:2] == ("GET", "/api/v1/computers/a1/runs/r2/conversation")
    await shoal.close()


async def test_computer_mcp_servers():
    crm = {"name": "crm", "url": "https://crm.example.com/mcp", "headers": {"Authorization": "Bearer {{secret:CRM_KEY}}"}}
    shoal, pc, calls = await make({
        ("PUT", "/computers/a1/mcp-servers"): (200, {"servers": [{**crm, "status": "Ready"}]}),
        ("GET", "/computers/a1/mcp-servers"): (200, {"servers": [{**crm, "status": "Ready"}]}),
    })
    assert (await pc.mcp_servers.set([crm]))[0]["status"] == "Ready"
    assert calls[-1][:2] == ("PUT", "/api/v1/computers/a1/mcp-servers")
    assert (await pc.mcp_servers.list())[0]["name"] == "crm"
    await shoal.close()


async def test_files_and_runs_with_files():
    shoal, pc, calls = await make({
        ("PUT", "/computers/a1/files"): (201, {"path": "uploads/r.png", "size": 3}),
        ("POST", "/computers/a1/runs"): (201, {"id": "r1", "state": "queued"}),
        ("POST", "/computers/a1/runs/r1/messages"): (200, {"id": "r1", "state": "running"}),
    })
    assert (await pc.files.upload("uploads/r.png", b"png"))["size"] == 3
    assert calls[-1][2] == {"path": "uploads/r.png"} and calls[-1][3] == b"png"
    run = await pc.agent.run("What is this?", files=["uploads/r.png"])
    assert calls[-1][3] == {"input": "What is this?", "files": ["uploads/r.png"]}
    await run.message(files=["uploads/b.png"])
    assert calls[-1][3] == {"input": "", "files": ["uploads/b.png"]}
    await shoal.close()


def sse(*frames):
    return "".join(frames).encode()


async def test_stream_text_and_steps():
    body = sse(
        ": keep-alive\n\n",
        'event: event\nid: 1\ndata: {"seq":1,"kind":"input","text":"hi"}\n\n',
        'event: delta\ndata: {"thread":"main","text":"Hel"}\n\n',
        'event: delta\ndata: {"thread":"main","text":"lo"}\n\n',
        'event: event\nid: 2\ndata: {"seq":2,"kind":"assistant","text":"Hello"}\n\n',
        'event: end\ndata: {"next":2,"missed":false}\n\n',
    )
    seen = []

    def handle(req: httpx.Request) -> httpx.Response:
        if req.url.path.endswith("/events"):
            seen.append((req.headers.get("accept"), req.headers.get("last-event-id"), req.url.params.get("after")))
            return httpx.Response(200, content=body, headers={"content-type": "text/event-stream"})
        if req.url.path.endswith("/runs/r1"):
            return httpx.Response(200, json={"id": "r1", "state": "waiting", "answer": "Hello"})
        if req.url.path.endswith("/computers"):
            return httpx.Response(200, json=PC)
        return httpx.Response(404, json={"error": {"code": "not_found", "message": "no"}})

    shoal = Shoal("sk_test", base_url="https://x.test/api/v1", http_client=httpx.AsyncClient(transport=httpx.MockTransport(handle)), max_retries=0)
    pc = await shoal.computer("a1")
    from shoal import Run
    run = Run._from(pc.agent, {"id": "r1", "state": "running"})
    out = [e async for e in run.stream()]
    assert "".join(e.text for e in out if e.type == "text") == "Hello"
    assert [e.step["kind"] for e in out if e.type == "step"] == ["input", "assistant"]
    assert seen == [("text/event-stream", "0", "0")]
    assert run.state == "waiting"


async def test_stream_stops_for_an_approval_and_resumes_after_a_cap():
    calls = {"events": 0}

    def handle(req: httpx.Request) -> httpx.Response:
        if req.url.path.endswith("/events"):
            calls["events"] += 1
            if calls["events"] == 1:  # the stream's ten minutes ran out with the run still going
                return httpx.Response(200, content=sse('event: event\ndata: {"seq":4,"kind":"tool_call"}\n\n', 'event: end\ndata: {"next":5}\n\n'))
            assert req.url.params.get("after") == "5"
            return httpx.Response(200, content=sse('event: event\ndata: {"seq":6,"kind":"approval","id":"ap1"}\n\n', ": hold\n\n"))
        if req.url.path.endswith("/runs/r1"):
            return httpx.Response(200, json={"id": "r1", "state": "running" if calls["events"] == 1 else "approval"})
        return httpx.Response(200, json=PC)

    shoal = Shoal("sk_test", base_url="https://x.test/api/v1", http_client=httpx.AsyncClient(transport=httpx.MockTransport(handle)), max_retries=0)
    pc = await shoal.computer("a1")
    from shoal import Run
    run = Run._from(pc.agent, {"id": "r1", "state": "running"})
    kinds = [e.step["kind"] async for e in run.stream() if e.type == "step"]
    assert kinds == ["tool_call", "approval"] and run.state == "approval" and calls["events"] == 2


async def test_stream_error_is_raised():
    def handle(req: httpx.Request) -> httpx.Response:
        if req.url.path.endswith("/events"):
            return httpx.Response(429, json={"error": {"code": "too_many_streams", "message": "too many"}})
        return httpx.Response(200, json=PC)

    shoal = Shoal("sk_test", base_url="https://x.test/api/v1", http_client=httpx.AsyncClient(transport=httpx.MockTransport(handle)), max_retries=0)
    pc = await shoal.computer("a1")
    from shoal import Run, ShoalError
    with pytest.raises(ShoalError):
        [e async for e in Run._from(pc.agent, {"id": "r1", "state": "running"}).stream()]


async def test_browser():
    import base64 as b64
    seen = []

    def handle(req: httpx.Request) -> httpx.Response:
        body = json.loads(req.content) if req.content else None
        seen.append((req.method, req.url.path, body))
        if req.url.path.endswith("/browser"):
            return httpx.Response(200, json={"state": "running", "tabs": 1, "controller": "agent"})
        if req.url.path.endswith("/browser/actions"):
            if body["action"] == "screenshot":
                return httpx.Response(200, json={"format": "png", "data": b64.b64encode(b"PNG!").decode(), "bytes": 8})
            if body["action"] == "click" and body.get("ref") == "e9":
                return httpx.Response(409, json={"error": {"code": "stale_ref", "message": "ref e9 is gone", "hint": "snapshot again"}})
            return httpx.Response(200, json={"ok": True, "url": "https://example.com/"})
        if req.url.path.endswith("/browser/live_view"):
            return httpx.Response(200, json={"url": "https://x/view", "mode": body["mode"], "expires_at": None})
        return httpx.Response(200, json=PC)

    shoal = Shoal("sk_test", base_url="https://x.test/api/v1", http_client=httpx.AsyncClient(transport=httpx.MockTransport(handle)), max_retries=0)
    pc = await shoal.computer("a1")
    assert (await pc.browser.status())["controller"] == "agent"
    await pc.browser.goto("https://example.com")
    await pc.browser.type("hello", ref="e3", submit=True)
    assert await pc.browser.screenshot() == b"PNG!"
    assert (await pc.browser.live_view("control"))["mode"] == "control"
    from shoal import ShoalError
    with pytest.raises(ShoalError) as e:
        await pc.browser.click(ref="e9")
    assert "gone" in str(e.value)
    acts = [b for m, p, b in seen if p.endswith("/actions")]
    assert acts[0] == {"action": "navigate", "url": "https://example.com"}
    assert acts[1] == {"action": "type", "value": "hello", "submit": True, "ref": "e3"}
    assert acts[2] == {"action": "screenshot", "full": False, "format": "png"}
