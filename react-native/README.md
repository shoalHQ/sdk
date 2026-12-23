# Shoal for React Native

Live events from your agents' computers in a React Native or Expo app (React on the web works too).

```sh
npm install @useshoal/react-native @useshoal/sdk
```

## No key in the app

A Shoal API key opens your whole organization, so it stays on your server. The app opens **connect links** that
your backend makes. Each link lasts a minute and carries only what you allow, such as one agent's events. The SDK
asks your backend for a fresh link each time it connects, passing the last event it received, so nothing is missed.

On your server (any server SDK; Node shown):

```ts
import { Shoal } from "@useshoal/sdk";
const shoal = new Shoal(); // SHOAL_API_KEY

app.get("/shoal-link", requireUser, async (req, res) => {
  // Only this user's agent, whatever the app asks for.
  res.json(await shoal.streamLink({ agentId: req.user.agentId, after: req.query.after || undefined }));
});
```

## In the app

```tsx
import { useShoalEvents } from "@useshoal/react-native";

function AgentActivity({ token }: { token: string }) {
  const { events, connected } = useShoalEvents(async ({ after }) => {
    const r = await fetch(`https://api.example.com/shoal-link?after=${after ?? ""}`, {
      headers: { authorization: `Bearer ${token}` },
    });
    return r.json(); // { url, expires_at }
  });
  return (
    <FlatList
      data={events}
      keyExtractor={(e) => e.id}
      renderItem={({ item }) => <Text>{item.type}</Text>}
      ListHeaderComponent={<Text>{connected ? "Live" : "Connecting…"}</Text>}
    />
  );
}
```

`useShoalEvents(getLink, { keep, enabled })` returns `{ events, last, connected, error }`. `events` holds the latest
`keep` (default 100), oldest first. Outside React, use `EventsStore` (`subscribe`, `getSnapshot`, `start`, `stop`)
or `streamFromLinks` from `@useshoal/sdk`.

Each event is `{ id, type, agent_id, created_at, data }`. An agent run's steps come as `agent.event`, with the run
id and the step's `kind` in `data`.

## Tests

```sh
npm install --legacy-peer-deps && npm test
```
