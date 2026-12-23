package com.useshoal.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * One event: `{ id, type, org, agent_id, created_at, data }`, the same body your server gets as a callback, so the
 * app can drop one it already showed from a push. An agent run's steps are `agent.event`.
 */
data class ShoalEvent(
    val id: String,
    val type: String,
    /** The organization's slug. */
    val org: String,
    val agentId: String?,
    val createdAt: String,
    val data: JSONObject,
)

/**
 * Asks your backend for a connect link (made there with the server SDK's `stream_link`), passing on the last event
 * id to pick up after. Return the link's `url`.
 */
fun interface LinkSource {
    suspend fun link(after: String?): String
}

/**
 * Shoal's live events in an Android app, from links your backend makes, so no API key ships in the app. The
 * stream keeps one WebSocket open, pings it, and on a drop asks for a new link and picks up after the last event,
 * so nothing is missed and nothing comes twice.
 *
 * ```
 * val shoal = ShoalEvents { after -> myApi.shoalLink(after).url }
 * lifecycleScope.launch {
 *     shoal.events().collect { e -> show(e.type, e.data) }
 * }
 * ```
 */
class ShoalEvents(
    private val getLink: LinkSource,
    private val client: OkHttpClient = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build(),
) {
    private val _connected = MutableStateFlow(false)

    /** True while a connection is open. */
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    /** The id of the last event received. */
    @Volatile
    var lastEventId: String? = null
        private set

    private val seen = LinkedHashSet<String>()

    /**
     * The events, for as long as the flow is collected. Starts after [after] when given, else from now. Collect it
     * once at a time.
     */
    fun events(after: String? = null): Flow<ShoalEvent> = channelFlow {
        if (after != null) lastEventId = after
        var backoff = 500L
        while (isActive) {
            val url = try {
                withAfter(getLink.link(lastEventId), lastEventId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                delay(jitter(backoff))
                backoff = minOf(backoff * 2, 30_000)
                continue
            }
            val incoming = Channel<String?>(Channel.UNLIMITED) // null: the connection ended
            val ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    incoming.trySend(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    incoming.trySend(null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    incoming.trySend(null)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    incoming.trySend(null)
                }
            })
            // The server answers the text "ping" with "pong".
            val pinger = launch {
                while (isActive) {
                    delay(PING_EVERY_MS)
                    ws.send("ping")
                }
            }
            try {
                while (true) {
                    // Silence past the limit means the connection is gone: make a new one.
                    val text = withTimeoutOrNull(IDLE_LIMIT_MS) { incoming.receive() } ?: break
                    if (text == "pong") continue
                    val m = try {
                        JSONObject(text)
                    } catch (e: Exception) {
                        continue
                    }
                    when (m.optString("op")) {
                        "hello" -> {
                            backoff = 500
                            _connected.value = true
                        }
                        "event" -> {
                            val e = m.optJSONObject("event") ?: continue
                            val id = e.optString("id")
                            if (id.isEmpty() || !remember(id)) continue
                            lastEventId = id
                            send(
                                ShoalEvent(
                                    id = id,
                                    type = e.optString("type"),
                                    org = e.optString("org"),
                                    agentId = if (e.isNull("agent_id")) null else e.optString("agent_id"),
                                    createdAt = e.optString("created_at"),
                                    data = e.optJSONObject("data") ?: JSONObject(),
                                ),
                            )
                        }
                    }
                }
            } finally {
                pinger.cancel()
                ws.cancel()
                _connected.value = false
            }
            delay(jitter(backoff))
            backoff = minOf(backoff * 2, 30_000)
        }
    }

    /** A reconnect replays from the last event, so a few can come twice: keep the latest ids. */
    private fun remember(id: String): Boolean = synchronized(seen) {
        if (!seen.add(id)) return false
        if (seen.size > SEEN_MAX) seen.remove(seen.first())
        true
    }

    private companion object {
        const val PING_EVERY_MS = 30_000L
        const val IDLE_LIMIT_MS = 75_000L
        const val SEEN_MAX = 1000

        fun jitter(ms: Long) = (ms * (0.5 + Math.random() / 2)).toLong()

        /** A link from a backend may not carry where to pick up: add it (the server checks it against the link's scope). */
        fun withAfter(url: String, after: String?): String =
            if (after == null || Regex("[?&]after=").containsMatchIn(url)) url
            else url + (if ('?' in url) "&" else "?") + "after=" + URLEncoder.encode(after, "UTF-8")
    }
}
