# Shoal for iOS and macOS

Live events from your agents' computers in a Swift app. iOS 15, macOS 12 and later; no dependencies.

```swift
.package(url: "https://github.com/shoalHQ/sdk", from: "0.3.10")
```

The code lives in the `swift` folder; the package manifest is at the repository root.

## Follow Shoal's agent, no key in the app

A Shoal API key opens your whole organization, so it stays on your server. Your backend gives the app a
**computer session**: a token for one computer that lasts up to a day. Shoal's agent runs on Shoal; with the session the app can:

- **follow and answer Shoal's agent** on the computer: start runs, see what it says and sends, answer its
  questions and approvals;
- **see what the agent shows the person**, live.

Nothing else in the organization is reachable. The SDK asks your backend for a new session before the current one
runs out, and again if a session ends early (rotating the computer's MCP key ends them all).

A session doesn't open the computer's MCP server: that's for an agent loop of your own, running on your server.

Your backend makes the session with a server SDK's `computer_session` (see the
[React Native README](../react-native/README.md) for an example); `ComputerSession` decodes its JSON.

## The computer

```swift
import Shoal

let pc = ShoalComputer(agentId: "agent-0042") {
    try JSONDecoder().decode(ComputerSession.self, from: try await myAPI.shoalSessionJSON())
}

// The agent: what it asks, and your answers.
var run = try await pc.agent.run("Book a table for two")
// A photo the person took: upload it under uploads/, then hand it to the agent.
try await pc.files.upload("uploads/photo.jpg", data: jpegData)
_ = try await pc.agent.run("What plant is this?", files: ["uploads/photo.jpg"])
try await run.wait()
for m in try await run.messages() { print(m.from, m.text) }   // the conversation; run.conversation() adds earlier runs
if run.state == "question" { try await run.reply(nil, "Tuesday") }   // it asked; one of its choices, if it gave some
if run.state == "approval" { try await run.approve() }
let answer = try await pc.agent.ask("What's on the calendar today?")

// What it shows the person, live.
for try await event in pc.events() {
    print(event.type, event.data["kind"]?.stringValue ?? "")
}
```

## The reply as it is written

Follow a run live: each step, and between them the reply as the model writes it. It ends when the run stops or waits for a person.

```swift
for try await e in run.stream() {
    if case .text("main", let piece) = e { reply += piece }
}
```

## The browser

`pc.browser.status()` and `pc.browser.liveView(mode: "control")` show the browser and give the person a link to watch the agent, or take over for a login. Actions in the browser stay with your backend's key.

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
