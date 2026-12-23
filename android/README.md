# Shoal for Android

Live events from your agents' computers in an Android app. Kotlin, on OkHttp and coroutines.

```kotlin
dependencies {
    implementation("com.useshoal:shoal-android:0.3.0")
}
```

## No key in the app

A Shoal API key opens your whole organization, so it stays on your server. The app opens **connect links** that
your backend makes with a server SDK's `stream_link`. Each link lasts a minute and carries only what you allow, such
as one agent's events. The SDK asks your backend for a fresh link each time it connects, passing the last event it
received, so nothing is missed. See the [React Native README](../react-native/README.md) for a backend example.

## Use

```kotlin
val shoal = ShoalEvents { after -> myApi.shoalLink(after = after).url }

lifecycleScope.launch {
    shoal.events().collect { event ->
        Log.d("shoal", "${event.type} ${event.data}")
    }
}

// In Compose
val connected by shoal.connected.collectAsState()
```

`events(after)` is a cold `Flow`: it connects when collected and closes when the collector is cancelled. It pings
every 30 seconds, reconnects with backoff, and drops any repeats. Each `ShoalEvent` has `id`, `type`, `agentId`,
`createdAt` and `data` (an `org.json.JSONObject`). An agent run's steps come as `agent.event`, with the run id and
the step's `kind` in `data`.

## Tests

```sh
gradle test
```
