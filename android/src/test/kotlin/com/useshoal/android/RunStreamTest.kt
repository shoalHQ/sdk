package com.useshoal.android

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RunStreamTest {
    @Test
    fun readsAFrame() {
        assertEquals("delta" to "{\"text\":\"Hi\"}", sseFrame(listOf("event: delta", "data: {\"text\":\"Hi\"}")))
        assertEquals("a\nb", sseFrame(listOf("data: a", "data: b"))?.second)
        assertNull(sseFrame(listOf(": keep-alive")))
    }

    @Test
    fun streamsTextStepsResumesAndStopsForAnApproval() = runBlocking {
        val server = MockWebServer()
        var streams = 0
        val targets = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                targets += "$path ${request.getHeader("Accept")}"
                if (path.contains("/events")) {
                    streams++
                    val body = if (streams == 1) {
                        ": keep-alive\n\nevent: event\nid: 1\ndata: {\"seq\":1,\"kind\":\"input\"}\n\nevent: delta\r\ndata: {\"thread\":\"main\",\"text\":\"Hel\"}\r\n\r\nevent: delta\ndata: {\"thread\":\"main\",\"text\":\"lo\"}\n\nevent: end\ndata: {\"next\":3}\n\n"
                    } else {
                        "event: event\ndata: {\"seq\":4,\"kind\":\"assistant\",\"text\":\"Hello\"}\n\nevent: event\ndata: {\"seq\":5,\"kind\":\"approval\",\"id\":\"ap1\"}\n\n: hold\n\n"
                    }
                    return MockResponse().setHeader("Content-Type", "text/event-stream").setChunkedBody(body, 17)
                }
                val state = if (streams > 1) "approval" else "running"
                return MockResponse().setBody("{\"id\":\"r1\",\"state\":\"$state\"}")
            }
        }
        server.start()
        val pc = ShoalComputer("a1", { ComputerSession("cs_test", Instant.now().plusSeconds(3600), "a1", null) }, baseUrl = server.url("/api/v1").toString().trimEnd('/'))
        val run = pc.agent.getRun("r1")
        val out = run.stream().toList()
        assertEquals("Hello", out.filterIsInstance<StreamEvent.Text>().joinToString("") { it.text })
        assertEquals(listOf("input", "assistant", "approval"), out.filterIsInstance<StreamEvent.Step>().map { it.step.optString("kind") })
        assertEquals("approval", run.state)
        val st = targets.filter { it.contains("/events") }
        assertTrue(st[0].contains("after=0") && st[0].endsWith("text/event-stream"), st.toString())
        assertTrue(st[1].contains("after=3"), st.toString())
        server.shutdown()
    }
}
