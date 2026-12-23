// An app with a computer session: runs the agent, checks the MCP config, then streams that computer's events.
import { Shoal, connectComputer } from "../dist/index.js";
const backend = new Shoal({ baseUrl: process.env.SHOAL_TEST_STREAM_URL }); // stands in for your server
const pc = connectComputer("a1", () => backend.computerSession("a1"), { baseUrl: process.env.SHOAL_TEST_STREAM_URL });
const run = await pc.agent.run("Reply with ok");
await run.wait({ pollMs: 10 });
if (run.answer !== "ok") { console.error("agent answer", run.answer); process.exit(1); }
const mcp = await pc.mcp();
if (!mcp.headers.Authorization.startsWith("Bearer cs_")) { console.error("mcp header"); process.exit(1); }
let ready = false;
for await (const e of pc.stream({ onConnect: () => { if (!ready) { ready = true; console.log("ready"); } } })) console.log("got", e.type, e.data.n);
