package com.useshoal.android

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.io.File
import java.time.Instant

/**
 * Runs only from the live workflow, which makes a computer with Shoal's agent on and passes its id. Against the real
 * API, with a computer session as an app holds: the computer, runs and answers, the conversation, a photo, a question
 * answered with reply(), and the live event stream.
 */
class LiveTest {
    @Test
    fun liveApp() = runBlocking {
        val key = System.getenv("SHOAL_TEST_KEY").orEmpty()
        val id = System.getenv("E2E_AGENT").orEmpty()
        val image = System.getenv("E2E_IMAGE").orEmpty()
        if (key.isEmpty() || id.isEmpty() || image.isEmpty()) {
            println("Live tests skipped: they need SHOAL_TEST_KEY, E2E_AGENT and E2E_IMAGE")
            return@runBlocking
        }
        val base = System.getenv("SHOAL_BASE_URL") ?: "https://dev.useshoal.com/api/v1"
        val http = OkHttpClient()
        // The app's backend: mints a session with the API key. The app itself only ever holds the session.
        val pc = ShoalComputer(id, {
            val req = Request.Builder().url("$base/computers/$id/sessions").header("Authorization", "Bearer $key")
                .post("{}".toRequestBody("application/json".toMediaType())).build()
            val o = JSONObject(http.newCall(req).execute().use { it.body!!.string() })
            ComputerSession(o.getString("token"), Instant.parse(o.getString("expires_at")), o.getString("agent_id"), o.optString("mcp_url", null))
        }, baseUrl = base)

        assertEquals(id, pc.get().getString("agent_id"), "a session reads its computer")

        val run = pc.agent.run("What is 6 times 7? Reply with the number only.").waitFor()
        assertTrue(run.answer.orEmpty().contains("42"), "the run answers: ${run.answer}")
        val msgs = run.messages()
        assertEquals("person", msgs.first().from)
        assertTrue(msgs.any { it.from == "agent" }, "messages() has the agent's answer")

        val next = run.followUp("And 6 times 8? Reply with the number only.").waitFor()
        assertTrue(next.answer.orEmpty().contains("48"), "follow-up answers: ${next.answer}")
        val convo = next.conversation()
        assertEquals(2, convo.runs.size, "conversation() covers both runs")

        val photo = File(image).readBytes()
        assertEquals(photo.size, pc.files.upload("uploads/photo.png", photo).getInt("size"), "the photo uploads")
        val p = pc.agent.run("What is the total on this receipt? Reply with the number only.", files = listOf("uploads/photo.png")).waitFor()
        assertTrue(p.answer.orEmpty().contains("13.45"), "the agent reads the photo: ${p.answer}")
        assertEquals(listOf("uploads/photo.png"), p.messages().first().files, "the message carries the photo")
        val refused = runCatching { pc.files.upload("notes/x.txt", "x".toByteArray()) }.isFailure
        assertTrue(refused, "a session can't upload outside uploads/")

        val q = pc.agent.run("Ask me which colour I want, offering exactly two choices: red and blue. Wait for my answer, then reply with the colour only.").waitFor()
        assertEquals("question", q.state, "the agent asks")
        q.reply(null, "blue")
        q.waitFor()
        assertTrue(q.answer.orEmpty().lowercase().contains("blue"), "reply() answers: ${q.answer}")

        // The reply as it is written.
        val essay = pc.agent.run("Write a 300-word essay about herons. Do not use any tools.")
        var streamed = ""
        var sawReply = false
        essay.stream().collect { e ->
            if (e is StreamEvent.Text && e.thread == "main" && !sawReply) streamed += e.text
            if (e is StreamEvent.Step && e.step.optString("kind") == "assistant") sawReply = true
        }
        assertTrue(streamed.length > 100, "text pieces arrived before the reply step: ${streamed.length}")
        assertEquals("waiting", essay.state)

        assertTrue(pc.agent.runs(10).size >= 5, "runs() lists them")
        // The live stream: one event arrives after a fresh run.
        val event: ShoalEvent = coroutineScope {
            val first = async { withTimeout(120_000) { pc.events().first() } }
            delay(3_000)
            pc.agent.run("Reply with ok.")
            first.await()
        }
        assertTrue(event.type.isNotEmpty(), "the stream delivered an event")
    }
}
