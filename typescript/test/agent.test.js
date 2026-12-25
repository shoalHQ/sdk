import { test } from "node:test";
import assert from "node:assert/strict";
import { Shoal, RefusedError, RunFailedError } from "../dist/index.js";

const PC = { id: "cmp_1", agent_id: "a1", status: "idle", blueprint: "default", size: "1gb", labels: [], internet: false, stop_when_idle: true, storage_bytes: 0, metadata: {} };

function fake(routes) {
  const calls = [];
  const fetch = async (url, init) => {
    const u = new URL(url);
    const body = !init.body ? undefined : typeof init.body === "string" ? JSON.parse(init.body) : init.body;
    calls.push({ method: init.method, path: u.pathname, query: Object.fromEntries(u.searchParams), body });
    const r = routes[`${init.method} ${u.pathname.replace("/api/v1", "")}`];
    const [status, out] = typeof r === "function" ? r(body, u) : r ?? [404, { error: { code: "not_found", message: "no route" } }];
    return new Response(status === 204 ? null : JSON.stringify(out), { status });
  };
  return { fetch, calls };
}
const make = async (routes) => {
  const f = fake({ "POST /computers": [200, PC], ...routes });
  const shoal = new Shoal({ apiKey: "sk_test", baseUrl: "https://x.test/api/v1", fetch: f.fetch, maxRetries: 0 });
  return { pc: await shoal.computer("a1"), calls: f.calls };
};

test("configure, update, skills and MCP servers", async () => {
  const out = { enabled: true, settings: { provider: "openai", model: "m" }, mcp_servers: [] };
  const { pc, calls } = await make({
    "PUT /computers/a1/agent": [200, out],
    "PATCH /computers/a1/agent": [200, out],
    "PUT /computers/a1/agent/skills": (b) => [200, { skills: b.skills }],
    "PUT /computers/a1/agent/mcp": (b) => [200, { servers: [{ ...b.servers[0], status: "Ready" }] }],
  });
  await pc.agent.configure({ provider: "openai", model: "m", wake_on: ["mail"] });
  assert.deepEqual(calls.at(-1).body, { provider: "openai", model: "m", wake_on: ["mail"] });
  await pc.agent.update({ effort: "high" });
  assert.equal(calls.at(-1).method, "PATCH");
  assert.equal((await pc.agent.skills.set([{ name: "style", content: "Be brief", always: true }]))[0].name, "style");
  const servers = await pc.agent.mcpServers.set([{ name: "crm", url: "https://crm.test/mcp", headers: { Authorization: "Bearer {{secret:CRM}}" } }]);
  assert.equal(servers[0].status, "Ready");
  assert.equal(calls.at(-1).body.servers[0].headers.Authorization, "Bearer {{secret:CRM}}");
  assert.ok(!("agent" in pc.toJSON()));
});

test("run, wait through an approval, read events", async () => {
  const states = ["running", "approval", "waiting"];
  const { pc, calls } = await make({
    "POST /computers/a1/runs": [201, { id: "r1", state: "queued" }],
    "GET /computers/a1/runs/r1": () => {
      const st = states.shift();
      return [200, { id: "r1", state: st, answer: st === "waiting" ? "42" : null, approvals: st === "approval" ? [{ id: "ap1", tool: "browser", action: null, args: null, expires_at: null }] : [] }];
    },
    "POST /computers/a1/runs/r1/approvals/ap1": [200, { id: "r1", state: "running" }],
    "GET /computers/a1/runs/r1/events": (b, u) => [200, { events: u.searchParams.get("after") === "0" ? [{ seq: 1, at: 0, kind: "assistant", text: "hi" }] : [], next: 1 }],
  });
  const run = await pc.agent.run("What is 6 x 7?");
  assert.deepEqual(calls.at(-1).body, { input: "What is 6 x 7?" });
  await run.wait({ pollMs: 0 });
  assert.equal(run.state, "approval");
  await run.approve();
  assert.deepEqual(calls.at(-1).body, { decision: "approve" });
  await run.wait({ pollMs: 0 });
  assert.equal(run.answer, "42");
  const steps = [];
  for await (const e of run.events({ follow: false })) steps.push(e);
  assert.equal(steps[0].text, "hi");
});

test("failures throw", async () => {
  const { pc } = await make({
    "POST /computers/a1/runs": [422, { error: { code: "refused", message: "agent is off" } }],
    "GET /computers/a1/runs/r2": [200, { id: "r2", state: "failed", error: "model key rejected" }],
  });
  await assert.rejects(pc.agent.run("hi"), RefusedError);
  const run = await pc.agent.getRun("r2");
  await assert.rejects(run.wait({ pollMs: 0 }), RunFailedError);
});

test("a question stops the wait, and reply answers it", async () => {
  const states = ["running", "question", "waiting"];
  const calls = [];
  const fetch = async (url, init) => {
    const u = new URL(url);
    const body = init?.body ? JSON.parse(init.body) : null;
    calls.push([init?.method ?? "GET", u.pathname, body]);
    const json = (status, b) => new Response(JSON.stringify(b), { status, headers: { "content-type": "application/json" } });
    if (u.pathname.endsWith("/computers")) return json(200, { id: "cmp_1", agent_id: "a1" });
    if (u.pathname.endsWith("/runs") && init?.method === "POST") return json(201, { id: "r1", state: "queued" });
    if (u.pathname.endsWith("/runs/r1/questions/q1"))
      return ["red", "blue"].includes(body.answer) ? json(200, { id: "r1", state: "running" }) : json(422, { error: { code: "refused", message: "not one of the choices" } });
    if (u.pathname.endsWith("/runs/r1")) {
      const st = states.length > 1 ? states.shift() : states[0];
      return json(200, { id: "r1", state: st, answer: st === "waiting" ? "blue" : null,
        questions: st === "question" ? [{ id: "q1", question: "Which colour?", choices: ["red", "blue"], expires_at: null }] : [] });
    }
    return json(404, { error: { code: "not_found", message: "no route" } });
  };
  const shoal = new Shoal({ apiKey: "sk_test", baseUrl: "https://x.test/api/v1", fetch, maxRetries: 0 });
  const pc = await shoal.computer("a1");
  const run = await pc.agent.run("Ask me a colour");
  await run.wait({ pollMs: 0 });
  assert.equal(run.state, "question");
  assert.deepEqual(run.questions[0].choices, ["red", "blue"]);
  await assert.rejects(() => run.reply("q1", "green"), RefusedError);
  await run.reply(null, "blue");
  assert.deepEqual(calls.at(-1), ["POST", "/api/v1/computers/a1/runs/r1/questions/q1", { answer: "blue" }]);
  await run.wait({ pollMs: 0 });
  assert.equal(run.answer, "blue");
});

test("a run as a conversation", async () => {
  const msgs = [
    { id: "r1:1", run: "r1", seq: 1, at: null, from: "person", type: "message", text: "Book a table" },
    { id: "r1:4", run: "r1", seq: 4, at: null, from: "agent", type: "question", text: "Which time?",
      question: { id: "q1", choices: ["7 pm", "8:30 pm"], state: "answered", answer: "8:30 pm" } },
  ];
  const { pc, calls } = await make({
    "POST /computers/a1/runs": [201, { id: "r2", state: "waiting" }],
    "GET /computers/a1/runs/r2/messages": [200, { run: { id: "r2" }, messages: msgs.slice(0, 1) }],
    "GET /computers/a1/runs/r2/conversation": [200, { runs: [{ id: "r1" }, { id: "r2" }], messages: msgs, more: false }],
  });
  const run = await pc.agent.run("Book a table");
  assert.equal((await run.messages())[0].from, "person");
  const convo = await run.conversation();
  assert.deepEqual(convo.runs.map((r) => r.id), ["r1", "r2"]);
  assert.equal(convo.messages[1].question.answer, "8:30 pm");
  assert.equal(calls.at(-1).path, "/api/v1/computers/a1/runs/r2/conversation");
});

test("a computer's MCP servers", async () => {
  const crm = { name: "crm", url: "https://crm.example.com/mcp", headers: { Authorization: "Bearer {{secret:CRM_KEY}}" } };
  const { pc, calls } = await make({
    "PUT /computers/a1/mcp-servers": [200, { servers: [{ ...crm, status: "Ready" }] }],
    "GET /computers/a1/mcp-servers": [200, { servers: [{ ...crm, status: "Ready" }] }],
  });
  assert.equal((await pc.mcpServers.set([crm]))[0].status, "Ready");
  assert.equal(calls.at(-1).method, "PUT");
  assert.equal(calls.at(-1).path, "/api/v1/computers/a1/mcp-servers");
  assert.equal((await pc.mcpServers.list())[0].name, "crm");
});

test("files go up and down, and runs and messages carry them", async () => {
  const { pc, calls } = await make({
    "PUT /computers/a1/files": [201, { path: "uploads/r.png", size: 3 }],
    "POST /computers/a1/runs": [201, { id: "r1", state: "queued" }],
    "POST /computers/a1/runs/r1/messages": [200, { id: "r1", state: "running" }],
  });
  assert.equal((await pc.files.upload("uploads/r.png", new Uint8Array([1, 2, 3]))).size, 3);
  assert.equal(calls.at(-1).query.path, "uploads/r.png");
  const run = await pc.agent.run("What is this?", { files: ["uploads/r.png"] });
  assert.deepEqual(calls.at(-1).body, { input: "What is this?", files: ["uploads/r.png"] });
  await run.message("", { files: ["uploads/b.png"] });
  assert.deepEqual(calls.at(-1).body, { input: "", files: ["uploads/b.png"] });
});

const sseBody = (frames) =>
  new ReadableStream({
    start(c) {
      const enc = new TextEncoder();
      // Split mid-frame, to check frames are joined across chunks.
      const all = frames.join("");
      c.enqueue(enc.encode(all.slice(0, 17)));
      c.enqueue(enc.encode(all.slice(17)));
      c.close();
    },
  });

test("stream gives the reply as it is written, and the steps", async () => {
  const seen = [];
  const fetch = async (url, init) => {
    const u = new URL(url);
    if (u.pathname.endsWith("/events")) {
      seen.push([init.headers.accept, init.headers["last-event-id"], u.searchParams.get("after")]);
      return new Response(
        sseBody([
          ": keep-alive\n\n",
          'event: event\nid: 1\ndata: {"seq":1,"kind":"input","text":"hi"}\n\n',
          'event: delta\r\ndata: {"thread":"main","text":"Hel"}\r\n\r\n',
          'event: delta\ndata: {"thread":"main","text":"lo"}\n\n',
          'event: event\nid: 2\ndata: {"seq":2,"kind":"assistant","text":"Hello"}\n\n',
          'event: end\ndata: {"next":2,"missed":false}\n\n',
        ]),
        { status: 200, headers: { "content-type": "text/event-stream" } },
      );
    }
    if (u.pathname.endsWith("/runs/r1")) return new Response(JSON.stringify({ id: "r1", state: "waiting", answer: "Hello" }), { status: 200 });
    if (u.pathname.endsWith("/runs")) return new Response(JSON.stringify({ id: "r1", state: "running" }), { status: 200 });
    return new Response(JSON.stringify(PC), { status: 200 });
  };
  const shoal = new Shoal({ apiKey: "sk_test", baseUrl: "https://x.test/api/v1", fetch, maxRetries: 0 });
  const pc = await shoal.computer("a1");
  const run = await pc.agent.run("hi");
  const out = [];
  for await (const e of run.stream()) out.push(e);
  assert.equal(out.filter((e) => e.type === "text").map((e) => e.text).join(""), "Hello");
  assert.deepEqual(out.filter((e) => e.type === "step").map((e) => e.step.kind), ["input", "assistant"]);
  assert.deepEqual(seen, [["text/event-stream", "0", "0"]]);
  assert.equal(run.state, "waiting");
});

test("stream stops for an approval and picks up after the server's cap", async () => {
  let n = 0;
  const fetch = async (url) => {
    const u = new URL(url);
    if (u.pathname.endsWith("/events")) {
      n++;
      if (n === 1) return new Response(sseBody(['event: event\ndata: {"seq":4,"kind":"tool_call"}\n\n', 'event: end\ndata: {"next":5}\n\n']), { status: 200 });
      assert.equal(u.searchParams.get("after"), "5");
      return new Response(sseBody(['event: event\ndata: {"seq":6,"kind":"approval","id":"ap1"}\n\n', ": hold\n\n"]), { status: 200 });
    }
    if (u.pathname.endsWith("/runs/r1")) return new Response(JSON.stringify({ id: "r1", state: n === 1 ? "running" : "approval" }), { status: 200 });
    if (u.pathname.endsWith("/runs")) return new Response(JSON.stringify({ id: "r1", state: "running" }), { status: 200 });
    return new Response(JSON.stringify(PC), { status: 200 });
  };
  const shoal = new Shoal({ apiKey: "sk_test", baseUrl: "https://x.test/api/v1", fetch, maxRetries: 0 });
  const run = await (await shoal.computer("a1")).agent.run("go");
  const kinds = [];
  for await (const e of run.stream()) if (e.type === "step") kinds.push(e.step.kind);
  assert.deepEqual(kinds, ["tool_call", "approval"]);
  assert.equal(run.state, "approval");
  assert.equal(n, 2);
});

test("stream raises the server's refusal", async () => {
  const fetch = async (url) => {
    const u = new URL(url);
    if (u.pathname.endsWith("/events")) return new Response(JSON.stringify({ error: { code: "too_many_streams", message: "too many" } }), { status: 429 });
    if (u.pathname.endsWith("/runs")) return new Response(JSON.stringify({ id: "r1", state: "running" }), { status: 200 });
    return new Response(JSON.stringify(PC), { status: 200 });
  };
  const shoal = new Shoal({ apiKey: "sk_test", baseUrl: "https://x.test/api/v1", fetch, maxRetries: 0 });
  const run = await (await shoal.computer("a1")).agent.run("go");
  await assert.rejects(async () => {
    for await (const _ of run.stream());
  });
});

test("browser: status, actions, screenshot and a refusal", async () => {
  const acts = [];
  const fetch = async (url, init) => {
    const u = new URL(url);
    const body = init.body ? JSON.parse(init.body) : null;
    const j = (v, status = 200) => new Response(JSON.stringify(v), { status });
    if (u.pathname.endsWith("/browser")) return j({ state: "running", tabs: 1, controller: "agent" });
    if (u.pathname.endsWith("/browser/actions")) {
      acts.push(body);
      if (body.action === "screenshot") return j({ format: "png", data: btoa("PNG!"), bytes: 8 });
      if (body.ref === "e9") return j({ error: { code: "stale_ref", message: "ref e9 is gone", hint: "snapshot again" } }, 409);
      return j({ ok: true });
    }
    if (u.pathname.endsWith("/browser/live_view")) return j({ url: "https://x/view", mode: body.mode, expires_at: null });
    return j(PC);
  };
  const shoal = new Shoal({ apiKey: "sk_test", baseUrl: "https://x.test/api/v1", fetch, maxRetries: 0 });
  const pc = await shoal.computer("a1");
  assert.equal((await pc.browser.status()).controller, "agent");
  await pc.browser.goto("https://example.com");
  await pc.browser.type("hello", { ref: "e3", submit: true });
  assert.equal(new TextDecoder().decode(await pc.browser.screenshot()), "PNG!");
  assert.equal((await pc.browser.liveView("control")).mode, "control");
  await assert.rejects(() => pc.browser.click({ ref: "e9" }), /gone/);
  assert.deepEqual(acts.slice(0, 3), [
    { action: "navigate", url: "https://example.com" },
    { action: "type", value: "hello", ref: "e3", submit: true },
    { action: "screenshot", full: false, format: "png" },
  ]);
});
