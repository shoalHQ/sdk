import { test } from "node:test";
import assert from "node:assert/strict";
import { Shoal, RefusedError, RunFailedError } from "../dist/index.js";

const PC = { id: "cmp_1", agent_id: "a1", status: "idle", blueprint: "default", size: "1gb", labels: [], internet: false, stop_when_idle: true, storage_bytes: 0, metadata: {} };

function fake(routes) {
  const calls = [];
  const fetch = async (url, init) => {
    const u = new URL(url);
    const body = init.body ? JSON.parse(init.body) : undefined;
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
