# Shoal for iOS and macOS

Live events from your agents' computers in a Swift app. iOS 15, macOS 12 and later; no dependencies.

```swift
.package(url: "https://github.com/shoalHQ/sdk", from: "0.3.0")
```

The code lives in the `swift` folder; the package manifest is at the repository root.

## No key in the app

A Shoal API key opens your whole organization, so it stays on your server. The app opens **connect links** that
your backend makes with a server SDK's `stream_link`. Each link lasts a minute and carries only what you allow, such
as one agent's events. The SDK asks your backend for a fresh link each time it connects, passing the last event it
received, so nothing is missed. See the [React Native README](../react-native/README.md) for a backend example.

## Use

```swift
import Shoal

let shoal = ShoalEvents { after in try await myAPI.shoalLink(after: after).url }
for try await event in shoal.events() {
    print(event.type, event.data["kind"]?.stringValue ?? "")
}
```

In SwiftUI:

```swift
struct Activity: View {
    @StateObject var live = ShoalEventsModel { after in try await MyAPI.shared.shoalLink(after: after).url }

    var body: some View {
        List(live.events) { Text($0.type) }
            .overlay(alignment: .top) { if !live.connected { ProgressView() } }
            .task { await live.run() }
    }
}
```

The stream pings every 30 seconds, reconnects with backoff, and drops any repeats. Each `ShoalEvent` has `id`,
`type`, `agentId`, `createdAt` and `data` (a `JSONValue`). An agent run's steps come as `agent.event`, with the run id
and the step's `kind` in `data`.

## Tests

```sh
swift test   # from the repository root
```
