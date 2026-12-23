import { test } from "node:test";
import assert from "node:assert/strict";
import { createHmac, randomUUID } from "node:crypto";
import { Shoal, verifyCallback, SignatureError, NotAvailableError, NotFoundError, InvalidRequestError } from "../dist/index.js";

const SECRET = "whsec_test";
const BODY = JSON.stringify({ id: "evt_1", type: "mail.received", org: "acme", agent_id: "a1", created_at: "2026-12-14T00:00:00Z", data: { x: 1 } });
const sign = (body, t = Date.now(), secret = SECRET) => `t=${t},v1=${createHmac("sha256", secret).update(`${t}.${body}`).digest("hex")}`;

test("verifyCallback accepts a good signature", async () => {
  const e = await verifyCallback(BODY, sign(BODY), SECRET);
  assert.equal(e.type, "mail.received");
  assert.deepEqual(e.data, { x: 1 });
});
test("verifyCallback refuses bad ones", async () => {
  await assert.rejects(verifyCallback(BODY, sign(BODY, Date.now(), "whsec_other"), SECRET), SignatureError);
  await assert.rejects(verifyCallback(BODY.replace("a1", "a2"), sign(BODY), SECRET), SignatureError);
  await assert.rejects(verifyCallback(BODY, sign(BODY, Date.now() - 600_000), SECRET), SignatureError);
  await assert.rejects(verifyCallback(BODY, null, SECRET), SignatureError);
});

const key = process.env.SHOAL_TEST_API_KEY;
test("computer lifecycle against a server", { skip: !key && "no SHOAL_TEST_API_KEY" }, async () => {
  const shoal = new Shoal({ apiKey: key });
  const agent = `sdk-ts-${randomUUID().slice(0, 8)}`;
  const pc = await shoal.computer(agent, { size: "1gb", metadata: { from: "test" } });
  assert.equal(pc.size, "1gb");
  assert.equal((await shoal.computer(agent, { size: "4gb" })).id, pc.id);
  await pc.update({ size: "2gb", internet: true });
  assert.equal(pc.size, "2gb");
  assert.equal(pc.internet, true);
  const all = [];
  for await (const c of shoal.computers()) all.push(c.agent_id);
  assert.ok(all.includes(agent));
  await pc.secrets.set("SDK_TOKEN", "s3cret");
  assert.ok((await pc.secrets.list()).some((s) => s.name === "SDK_TOKEN"));
  await pc.secrets.delete("SDK_TOKEN");
  await assert.rejects(pc.start(), NotAvailableError);
  assert.throws(() => pc.mcp(), NotAvailableError);
  assert.ok(!("t" in JSON.parse(JSON.stringify(pc))));
  await pc.delete();
  await assert.rejects(shoal.getComputer(agent), NotFoundError);
  await assert.rejects(shoal.computer("bad id!"), InvalidRequestError);
  const bp = await shoal.blueprints.put("sdk-ts-test", { init_script: "#!/bin/bash\necho hi\n", tools: ["files", "git"] });
  assert.deepEqual(bp.tools, ["files", "git"]);
  const u = await shoal.usage({ by: "computer" });
  assert.ok(Array.isArray(u.computers));
  const evs = [];
  for await (const e of shoal.events({ limit: 2 })) evs.push(e);
  assert.ok(evs.length <= 2);
});
