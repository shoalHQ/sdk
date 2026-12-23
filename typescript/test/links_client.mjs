// The app side of testserver/drive.py: no key, only links from a "backend" (here, the stand-in's API).
import { Shoal, streamFromLinks } from "../dist/index.js";
const backend = new Shoal({ baseUrl: process.env.SHOAL_TEST_STREAM_URL }); // stands in for your server
let ready = false;
const events = streamFromLinks(
  async ({ after }) => backend.streamLink({ agentId: "a1", after }),
  { onConnect: () => { if (!ready) { ready = true; console.log("ready"); } } },
);
for await (const e of events) console.log("got", e.type, e.data.n);
