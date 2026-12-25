# Shoal for Android

Live events from your agents' computers in an Android app. Kotlin, on OkHttp and coroutines.

```kotlin
dependencies {
    implementation("com.useshoal:shoal-android:0.3.10")
}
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

Your backend makes the session with a server SDK's `computer_session` (see the
[React Native README](../react-native/README.md) for an example) and passes the JSON on.

## The computer

```kotlin
val pc = ShoalComputer("agent-0042") { ComputerSession.fromJson(myApi.shoalSession()) }

// The agent: what it asks, and your answers.
val run = pc.agent.run("Book a table for two").waitFor()
// A photo the person took: upload it under uploads/, then hand it to the agent.
pc.files.upload("uploads/photo.jpg", jpegBytes)
pc.agent.run("What plant is this?", files = listOf("uploads/photo.jpg"))
run.messages().forEach { println("${it.from}: ${it.text}") }   // the conversation; run.conversation() adds earlier runs
if (run.state == "question") run.reply(null, "Tuesday")   // it asked; one of its choices, if it gave some
if (run.state == "approval") run.approve()
val answer = pc.agent.ask("What's on the calendar today?")

// What it shows the person, live.
lifecycleScope.launch {
    pc.events().collect { e -> Log.d("shoal", "${e.type} ${e.data}") }
}
```

A `Run` has `id`, `state`, `answer`, `error`, `questions`, `approvals`, and `refresh`, `waitFor`, `steps`, `message`, `reply`, `approve`,
`deny`, `cancel` and `followUp`. Errors are `ShoalException` with `status`, `code` and `message`.

## The reply as it is written

Follow a run live: each step, and between them the reply as the model writes it. It ends when the run stops or waits for a person.

```kotlin
run.stream().collect { e ->
    if (e is StreamEvent.Text && e.thread == "main") reply.value += e.text
}
```

## The browser

`pc.browser.status()` and `pc.browser.liveView("control")` show the browser and give the person a link to watch the agent, or take over for a login. Actions in the browser stay with your backend's key.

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
