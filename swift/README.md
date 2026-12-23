# Shoal for iOS and macOS

Live events from your agents' computers in a Swift app. iOS 15, macOS 12 and later; no dependencies.

```swift
.package(url: "https://github.com/shoalHQ/sdk", from: "0.3.0")
```

The code lives in the `swift` folder; the package manifest is at the repository root.

## Two ways to use a computer, no key in the app

A Shoal API key opens your whole organization, so it stays on your server. Your backend gives the app a
**computer session**: a token for one computer that lasts up to a day. With it the app can:

- **drive Shoal's agent loop** on the computer: start runs, follow their steps, send messages, answer approvals;
- **use the computer's MCP server** directly, for an agent of your own;
- **receive the computer's live events**.

Nothing else in the organization is reachable. The SDK asks your backend for a new session before the current one
runs out, and again if a session ends early (rotating the computer's MCP key ends them all).

Your backend makes the session with a server SDK's `computer_session` (see the
[React Native README](../react-native/README.md) for an example); `ComputerSession` decodes its JSON.

## The computer

```swift
import Shoal

let pc = ShoalComputer(agentId: "agent-0042") {
    try JSONDecoder().decode(ComputerSession.self, from: try await myAPI.shoalSessionJSON())
}

// The agent loop.
var run = try await pc.agent.run("Book a table for two")
try await run.wait()
if run.state == "approval" { try await run.approve() }
let answer = try await pc.agent.ask("What's on the calendar today?")

// The computer's MCP server, for an agent of your own.
let mcp = try await pc.mcp() // url + headers

// Everything that happens on it.
for try await event in pc.events() {
    print(event.type, event.data["kind"]?.stringValue ?? "")
}
```

## Events only

If the app only shows activity, your backend can hand it stream links instead (`stream_link`), which last a minute
and can't be widened:

```swift
@StateObject var live = ShoalEventsModel { after in try await MyAPI.shared.shoalLink(after: after).url }
// List(live.events) { Text($0.type) }.task { await live.run() }
```

The stream pings every 30 seconds, reconnects with backoff, and drops any repeats. Each `ShoalEvent` has `id`,
`type`, `agentId`, `createdAt` and `data` (a `JSONValue`).

## Tests

```sh
swift test   # from the repository root
```
