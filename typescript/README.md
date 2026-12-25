# Shoal for TypeScript

Give each of your AI agents its own computer.

```shell
npm install @useshoal/sdk
```

```ts
import { Shoal } from "@useshoal/sdk";

const shoal = new Shoal(); // reads SHOAL_API_KEY
const pc = await shoal.computer("agent-0042", { blueprint: "bookkeeper" });
await pc.secrets.set("QUICKBOOKS_TOKEN", token);
```

Let Shoal run the agent on the computer, with your model key:

```ts
await pc.agent.configure({ provider: "openai", model: "gpt-5", wake_on: ["mail"] });
await pc.mcpServers.set([   // the computer's: code mode and the agent call them
  { name: "crm", url: "https://crm.example.com/mcp", headers: { Authorization: "Bearer {{secret:CRM_KEY}}" } },
]);
await pc.agent.skills.set([{ name: "reply-style", content: "Sign every reply as Acme Support.", always: true }]);

const run = await pc.agent.run("File the receipts that arrived today");
for await (const step of run.events()) console.log(step.kind, step.text ?? ""); // optional: watch it work
console.log((await run.wait()).answer);
await pc.files.upload("uploads/receipt.png", bytes);                           // images and other files
await pc.agent.run("What is the total?", { files: ["uploads/receipt.png"] });
for (const m of await run.messages()) console.log(m.from, m.text); // the conversation

console.log(await pc.agent.ask("How many receipts are filed?")); // run and wait in one call
```

Check callbacks before trusting them:

```ts
import { verifyCallback } from "@useshoal/sdk";

const event = await verifyCallback(await req.text(), req.headers.get("shoal-signature"), process.env.SHOAL_CALLBACK_SECRET!);
```

No dependencies. Works in Node 18+, Bun, Deno and Cloudflare Workers.

Docs: https://dev.useshoal.com/docs/sdk-typescript

## The reply as it is written

Follow a run live: each step, and between them the reply as the model writes it. It ends when the run stops or waits for a person.

```ts
const run = await pc.agent.run("Summarise this week's mail");
for await (const e of run.stream())
  if (e.type === "text" && e.thread === "main") process.stdout.write(e.text);
console.log(run.state); // refreshed when the stream ends
```

## The browser

Drive the computer's browser from your code, with the same actions Shoal's agent has: `act(action, …)` runs any of them, and the common ones have their own methods. A stopped browser starts for an action.

```ts
await pc.browser.goto("https://news.ycombinator.com");
const page = await pc.browser.snapshot(); // the page as text, with refs
await pc.browser.click({ text: "new" });
const png = await pc.browser.screenshot();
const link = await pc.browser.liveView("view"); // for a person to watch
```

## Live events

One WebSocket, kept open by the SDK: it pings, reconnects, and picks up after the last event it received.

```ts
for await (const event of shoal.stream({ types: ["mail.received", "agent.*"] })) {
  console.log(event.type, event.agent_id, event.data);
}
```

`pc.stream()` is one computer's events. Node 22+, Deno, Bun and browsers have a WebSocket; on Node 18 or 20, pass
`new Shoal({ WebSocket })` with the one from the `ws` package.
