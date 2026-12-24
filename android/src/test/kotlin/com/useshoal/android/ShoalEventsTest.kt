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
        """{"op":"event","event":{"id":"$id","type":"mail.received","org":"acme","agent_id":"a1","created_at":"x","data":{"n":$n}}}"""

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

class ShoalComputerTest {
    @Test
    fun runsTheAgentWithASessionAndRenewsIt() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"unauthorized","message":"ended"}}"""))
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"id":"r1","state":"queued"}"""))
        server.enqueue(MockResponse().setBody("""{"id":"r1","state":"approval","approvals":[{"id":"ap1"}]}"""))
        server.enqueue(MockResponse().setBody("""{"id":"r1","state":"running"}"""))
        server.enqueue(MockResponse().setBody("""{"id":"r1","state":"question","questions":[{"id":"q1","question":"Which colour?","choices":["red","blue"]}]}"""))
        server.enqueue(MockResponse().setBody("""{"id":"r1","state":"running"}"""))
        server.enqueue(MockResponse().setBody("""{"id":"r1","state":"waiting","answer":"ok"}"""))
        server.start()
        var sessions = 0
        val pc = ShoalComputer("a1", {
            sessions++
            ComputerSession("cs_$sessions", java.time.Instant.now().plusSeconds(3600), "a1", null)
        }, baseUrl = server.url("/api/v1").toString().trimEnd('/'))
        val run = pc.agent.run("hi")
        assertEquals(2, sessions) // the first was refused, so it asked again
        run.waitFor(pollMs = 1)
        assertEquals("approval", run.state)
        run.approve()
        run.waitFor(pollMs = 1)
        assertEquals("question", run.state)
        assertEquals("blue", run.questions.single().getJSONArray("choices").getString(1))
        run.reply(null, "blue")
        run.waitFor(pollMs = 1)
        assertEquals("ok", run.answer)
        server.takeRequest()
        assertEquals("Bearer cs_2", server.takeRequest().getHeader("Authorization"))
        assertEquals("/api/v1/computers/a1/runs/r1", server.takeRequest().path)
        server.shutdown()
    }

    @Test
    fun readsARunAsAConversation() = runBlocking {
        val server = MockWebServer()
        val question = """{"id":"r1:4","run":"r1","seq":4,"at":null,"from":"agent","type":"question","text":"Which time?","question":{"id":"q1","choices":["7 pm","8:30 pm"],"state":"answered","answer":"8:30 pm"}}"""
        val person = """{"id":"r1:1","run":"r1","seq":1,"at":null,"from":"person","type":"message","text":"Book a table"}"""
        server.enqueue(MockResponse().setBody("""{"id":"r2","state":"waiting"}"""))
        server.enqueue(MockResponse().setBody("""{"run":{"id":"r2"},"messages":[$person]}"""))
        server.enqueue(MockResponse().setBody("""{"runs":[{"id":"r1"},{"id":"r2"}],"messages":[$person,$question],"more":false}"""))
        server.start()
        val pc = ShoalComputer("a1", { ComputerSession("cs_1", java.time.Instant.now().plusSeconds(3600), "a1", null) },
            baseUrl = server.url("/api/v1").toString().trimEnd('/'))
        val run = pc.agent.getRun("r2")
        assertEquals("person", run.messages().single().from)
        val convo = run.conversation()
        assertEquals(2, convo.runs.size)
        assertEquals("8:30 pm", convo.messages[1].question?.answer)
        assertEquals(listOf("7 pm", "8:30 pm"), convo.messages[1].question?.choices)
        server.takeRequest()
        assertEquals("/api/v1/computers/a1/runs/r2/messages", server.takeRequest().path)
        assertEquals("/api/v1/computers/a1/runs/r2/conversation", server.takeRequest().path)
        server.shutdown()
    }

    @Test
    fun uploadsAPhotoAndRunsWithIt() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"path":"uploads/p.jpg","size":3}"""))
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"id":"r1","state":"queued"}"""))
        server.start()
        val pc = ShoalComputer("a1", { ComputerSession("cs_1", java.time.Instant.now().plusSeconds(3600), "a1", null) },
            baseUrl = server.url("/api/v1").toString().trimEnd('/'))
        assertEquals(3, pc.files.upload("uploads/p.jpg", byteArrayOf(1, 2, 3)).getInt("size"))
        val up = server.takeRequest()
        assertEquals("/api/v1/computers/a1/files?path=uploads%2Fp.jpg", up.path)
        assertEquals("application/octet-stream", up.getHeader("Content-Type"))
        assertEquals(3, up.bodySize.toInt())
        pc.agent.run("What plant is this?", files = listOf("uploads/p.jpg"))
        val sent = org.json.JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("What plant is this?", sent.getString("input"))
        assertEquals("uploads/p.jpg", sent.getJSONArray("files").getString(0))
        server.shutdown()
    }
}
