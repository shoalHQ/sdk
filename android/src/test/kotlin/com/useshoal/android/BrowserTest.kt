package com.useshoal.android

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class BrowserTest {
    @Test
    fun statusAndLiveView() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("{\"state\":\"running\",\"tabs\":1,\"controller\":\"agent\"}"))
        server.enqueue(MockResponse().setBody("{\"url\":\"https://x/view\",\"mode\":\"control\",\"expires_at\":null}"))
        server.start()
        val pc = ShoalComputer("a1", { ComputerSession("cs_test", Instant.now().plusSeconds(3600), "a1", null) }, baseUrl = server.url("/api/v1").toString().trimEnd('/'))
        assertEquals("agent", pc.browser.status().getString("controller"))
        assertEquals("control", pc.browser.liveView("control").getString("mode"))
        assertEquals("/api/v1/computers/a1/browser", server.takeRequest().path)
        val lv = server.takeRequest()
        assertEquals("/api/v1/computers/a1/browser/live_view", lv.path)
        assertEquals("{\"mode\":\"control\"}", lv.body.readUtf8())
        server.shutdown()
    }
}
