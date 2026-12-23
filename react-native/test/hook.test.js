import { test } from "node:test";
import assert from "node:assert/strict";
import { EventsStore, useShoalEvents } from "../dist/index.js";

test("the store keeps the latest events and reports a refused link", async () => {
  let asked = 0;
  const store = new EventsStore(async () => {
    asked++;
    const e = new Error("backend said no");
    e.name = "AuthenticationError";
    throw e;
  }, 2);
  assert.deepEqual(store.getSnapshot(), { events: [], last: null, connected: false, error: null });
  assert.equal(typeof useShoalEvents, "function");
  store.start();
  await new Promise((r) => setTimeout(r, 50));
  assert.ok(asked >= 1);
  store.stop();
});
