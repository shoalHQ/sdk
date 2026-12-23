// The React Native store fed by a computer on a session, as useShoalEvents(useShoalComputer(...)) is.
import { Shoal } from "@useshoal/sdk";
import { EventsStore, connectComputer } from "../dist/index.js";
const base = process.env.SHOAL_TEST_STREAM_URL;
const backend = new Shoal({ baseUrl: base }); // stands in for your server
const pc = connectComputer("a1", () => backend.computerSession("a1"), { baseUrl: base });
const store = new EventsStore(pc, 10);
let ready = false;
let shown = 0;
store.subscribe(() => {
  const s = store.getSnapshot();
  if (s.connected && !ready) { ready = true; console.log("ready"); }
  while (shown < s.events.length) { const e = s.events[shown++]; console.log("got", e.type, e.data.n); }
});
store.start();
