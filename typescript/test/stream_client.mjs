// The TypeScript side of testserver/drive.py: prints `ready`, then `got <type> <n>` per event.
import { Shoal } from "../dist/index.js";
const shoal = new Shoal({ baseUrl: process.env.SHOAL_TEST_STREAM_URL });
let ready = false;
const events = shoal.stream({ agentId: "a1", onConnect: () => { if (!ready) { ready = true; console.log("ready"); } } });
for await (const e of events) console.log("got", e.type, e.data.n);
