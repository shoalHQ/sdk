package com.useshoal.android

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.Test
import kotlin.test.assertEquals

class ShoalEventsTest {
    private fun frame(id: String, n: Int) =
        """{"op":"event","event":{"id":"$id","type":"mail.received","agent_id":"a1","created_at":"x","data":{"n":$n}}}"""

    @Test
    fun receivesDedupesAndPicksUpAfterADrop() = runBlocking {
        val server = MockWebServer()
        // First connection: two events (one twice), then the server drops it.
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("""{"op":"hello"}""")
                webSocket.send(frame("evt_1", 1))
                webSocket.send(frame("evt_1", 1))
                webSocket.send(frame("evt_2", 2))
                webSocket.close(1012, "reconnect")
            }
        }))
        // Second connection: the replay repeats evt_2, then a new one.
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("""{"op":"hello"}""")
                webSocket.send(frame("evt_2", 2))
                webSocket.send(frame("evt_3", 3))
            }
        }))
        server.start()
        val asked = mutableListOf<String?>()
        val events = ShoalEvents({ after ->
            asked += after
            server.url("/connect?ticket=t").toString().replace("http", "ws")
        })
        val got = withTimeout(20_000) { events.events().take(3).toList() }
        assertEquals(listOf("evt_1", "evt_2", "evt_3"), got.map { it.id })
        assertEquals(3, got.last().data.getInt("n"))
        assertEquals(listOf(null, "evt_2"), asked.take(2))
        server.shutdown()
    }
}
