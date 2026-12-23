# Shoal for React Native

Live events from your agents' computers in a React Native or Expo app (React on the web works too).

```sh
npm install @useshoal/react-native @useshoal/sdk
```

## Two ways to use a computer, no key in the app

A Shoal API key opens your whole organization, so it stays on your server. Your backend gives the app a
**computer session**: a token for one computer that lasts up to a day. With it the app can:

- **drive Shoal's agent loop** on the computer: start runs, follow their steps, send messages, answer approvals;
- **use the computer's MCP server** directly, for an agent of your own;
- **receive the computer's live events**.

Nothing else in the organization is reachable. The SDK asks your backend for a new session before the current one
runs out, and again if a session ends early (rotating the computer's MCP key ends them all).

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

  // The agent loop.
  const { run, steps, busy, start, approve, deny } = useAgentRun(pc);

  // Everything that happens on the computer.
  const { events, connected } = useShoalEvents(pc);

  // start("Book a table for two"); render steps; when run?.state === "approval", show approve() / deny().
}
```

- `useAgentRun(pc)` returns `{ run, steps, busy, error, start, followUp, message, approve, deny, cancel }`. `steps` are
  the run's `agent.event` steps as they happen, with Kode's `kind` (assistant, tool_call, task, state, ...) in `data`.
- `useShoalEvents(pc, { keep, enabled })` returns `{ events, last, connected, error }`.
- `await pc.mcp()` returns `{ url, headers }` for an MCP client of your own. The header carries the current session,
  so ask again when it nears its end.
- Outside React: `connectComputer(agentId, getSession)` from `@useshoal/sdk`, with `pc.agent.run()`, `pc.mcp()` and
  `pc.stream()`.

### Events only

If the app only shows activity, your backend can hand it stream links instead (`shoal.streamLink({ agentId })`).
Each link lasts a minute and can't be widened. `useShoalEvents(async ({ after }) => fetchLinkFromBackend(after))`
opens them.

## Tests

```sh
npm install --legacy-peer-deps && npm test
```
