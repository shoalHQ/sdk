# Shoal for React Native

Live events from your agents' computers in a React Native or Expo app (React on the web works too).

```sh
npm install @useshoal/react-native @useshoal/sdk
```

## Follow Shoal's agent, no key in the app

A Shoal API key opens your whole organization, so it stays on your server. Your backend gives the app a
**computer session**: a token for one computer that lasts up to a day. Shoal's agent runs on Shoal; with the session the app can:

- **follow and answer Shoal's agent** on the computer: start runs, see what it says and sends, answer its
  questions and approvals;
- **see what the agent shows the person**, live.

Nothing else in the organization is reachable. The SDK asks your backend for a new session before the current one
runs out, and again if a session ends early (rotating the computer's MCP key ends them all).

A session doesn't open the computer's MCP server: that's for an agent loop of your own, running on your server.

On your server (any server SDK; Node shown), give the signed-in user a session for their computer only:

```ts
import { Shoal } from "@useshoal/sdk";
const shoal = new Shoal(); // SHOAL_API_KEY

app.post("/shoal-session", requireUser, async (req, res) => {
  res.json(await shoal.computerSession(req.user.agentId, { ttlSecs: 3600 }));
  // { token, expires_at, agent_id, mcp_url }
});
```

## In the app

```tsx
import { useShoalComputer, useAgentRun, useShoalEvents } from "@useshoal/react-native";

function Chat({ agentId, token }: { agentId: string; token: string }) {
  const pc = useShoalComputer(agentId, async () => {
    const r = await fetch("https://api.example.com/shoal-session", { method: "POST", headers: { authorization: `Bearer ${token}` } });
    return r.json();
  });

  // The agent: what it says, asks and sends, and your answers.
  const { run, steps, busy, start, reply, approve, deny } = useAgentRun(pc);

  // Everything that happens on the computer.
  const { events, connected } = useShoalEvents(pc);

  // start("Book a table for two"); render steps;
  // when run?.state === "question", show run.questions[0] and reply(answer);
  // when it is "approval", show approve() / deny().
}
```

- Send a photo: `await pc.files.upload("uploads/photo.jpg", bytes)`, then `start("What plant is this?", ["uploads/photo.jpg"])`.
  A session uploads under `uploads/` only.
- `useAgentRun(pc)` returns `{ run, steps, history, busy, error, start, open, followUp, message, reply, approve, deny, cancel }`.
  `open(runId)` opens an earlier run (an id from `pc.agent.runs()`): `history` holds the conversation so far, each message
  from the person, the agent or Shoal, and
  `message`, `followUp`, `reply`, `approve` and `deny` act on it.
  `steps` are what the person should see, as it happens: `agent.said`, `agent.question`, `agent.needs_approval`,
  `agent.sent`, then `agent.answered` or `agent.failed`. Never its tool calls.
- `useShoalEvents(pc, { keep, enabled })` returns `{ events, last, connected, error }`.
- Outside React: `connectComputer(agentId, getSession)` from `@useshoal/sdk`, with `pc.agent.run()` and `pc.stream()`.

### The reply as it is written

`draft` from `useAgentRun` is the reply the agent is writing now. React Native's own `fetch` can't read a stream as it arrives, so pass Expo's:

```tsx
import { fetch } from "expo/fetch";

const pc = useShoalComputer("agent-0042", getSession, { fetch });
const { steps, draft } = useAgentRun(pc);
```

### The browser

`pc.browser.status()` and `pc.browser.liveView("control")` show the browser and give the person a link to watch the agent, or take over for a login. Actions in the browser stay with your backend's key.

### Events only

If the app only shows activity, your backend can hand it stream links instead (`shoal.streamLink({ agentId })`).
Each link lasts a minute and can't be widened. `useShoalEvents(async ({ after }) => fetchLinkFromBackend(after))`
opens them.

## Tests

```sh
npm install --legacy-peer-deps && npm test
```
