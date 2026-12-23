# Shoal for Android

Live events from your agents' computers in an Android app. Kotlin, on OkHttp and coroutines.

```kotlin
dependencies {
    implementation("com.useshoal:shoal-android:0.3.0")
}
```

## Two ways to use a computer, no key in the app

A Shoal API key opens your whole organization, so it stays on your server. Your backend gives the app a
**computer session**: a token for one computer that lasts up to a day. With it the app can:

- **drive Shoal's agent loop** on the computer: start runs, follow their steps, send messages, answer approvals;
- **use the computer's MCP server** directly, for an agent of your own;
- **receive the computer's live events**.

Nothing else in the organization is reachable. The SDK asks your backend for a new session before the current one
runs out, and again if a session ends early (rotating the computer's MCP key ends them all).

Your backend makes the session with a server SDK's `computer_session` (see the
[React Native README](../react-native/README.md) for an example) and passes the JSON on.

## The computer

```kotlin
val pc = ShoalComputer("agent-0042") { ComputerSession.fromJson(myApi.shoalSession()) }

// The agent loop.
val run = pc.agent.run("Book a table for two").waitFor()
if (run.state == "approval") run.approve()
val answer = pc.agent.ask("What's on the calendar today?")

// The computer's MCP server, for an agent of your own.
val mcp = pc.mcp() // url + headers

// Everything that happens on it.
lifecycleScope.launch {
    pc.events().collect { e -> Log.d("shoal", "${e.type} ${e.data}") }
}
```

A `Run` has `id`, `state`, `answer`, `error`, `approvals`, and `refresh`, `waitFor`, `steps`, `message`, `approve`,
`deny`, `cancel` and `followUp`. Errors are `ShoalException` with `status`, `code` and `message`.

## Events only

If the app only shows activity, your backend can hand it stream links instead (`stream_link`), which last a minute
and can't be widened:

```kotlin
val live = ShoalEvents { after -> myApi.shoalLink(after = after).url }
live.events().collect { e -> show(e) }
val connected by live.connected.collectAsState() // in Compose
```

`events()` is a cold `Flow`: it connects when collected and closes when the collector is cancelled. It pings every
30 seconds, reconnects with backoff, and drops any repeats.

## Tests

```sh
gradle test
```
