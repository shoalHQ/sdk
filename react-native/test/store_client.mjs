// The React Native side of testserver/drive.py: the store behind useShoalEvents, fed by backend links.
import { Shoal } from "@useshoal/sdk";
import { EventsStore } from "../dist/index.js";
const backend = new Shoal({ baseUrl: process.env.SHOAL_TEST_STREAM_URL }); // stands in for your server
const store = new EventsStore(({ after }) => backend.streamLink({ agentId: "a1", after }), 10);
let ready = false;
let shown = 0;
store.subscribe(() => {
  const s = store.getSnapshot();
  if (s.connected && !ready) { ready = true; console.log("ready"); }
  while (shown < s.events.length) { const e = s.events[shown++]; console.log("got", e.type, e.data.n); }
});
store.start();
