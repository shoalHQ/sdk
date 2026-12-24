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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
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
        assumeTrue("Live tests need SHOAL_TEST_KEY, E2E_AGENT and E2E_IMAGE", key.isNotEmpty() && id.isNotEmpty() && image.isNotEmpty())
        val base = System.getenv("SHOAL_BASE_URL") ?: "https://dev.useshoal.com/api/v1"
        val http = OkHttpClient()
        // The app's backend: mints a session with the API key. The app itself only ever holds the session.
        val pc = ShoalComputer(id, {
            val req = Request.Builder().url("$base/computers/$id/sessions").header("Authorization", "Bearer $key")
                .post("{}".toRequestBody("application/json".toMediaType())).build()
            val o = JSONObject(http.newCall(req).execute().use { it.body!!.string() })
            ComputerSession(o.getString("token"), Instant.parse(o.getString("expires_at")), o.getString("agent_id"), o.optString("mcp_url", null))
        }, baseUrl = base)

        assertEquals("a session reads its computer", id, pc.get().getString("agent_id"))

        val run = pc.agent.run("What is 6 times 7? Reply with the number only.").waitFor()
        assertTrue("the run answers: ${run.answer}", run.answer.orEmpty().contains("42"))
        val msgs = run.messages()
        assertEquals("person", msgs.first().from)
        assertTrue("messages() has the agent's answer", msgs.any { it.from == "agent" })

        val next = run.followUp("And 6 times 8? Reply with the number only.").waitFor()
        assertTrue("follow-up answers: ${next.answer}", next.answer.orEmpty().contains("48"))
        val convo = next.conversation()
        assertEquals("conversation() covers both runs", 2, convo.runs.size)

        val photo = File(image).readBytes()
        assertEquals("the photo uploads", photo.size, pc.files.upload("uploads/photo.png", photo).getInt("size"))
        val p = pc.agent.run("What is the total on this receipt? Reply with the number only.", files = listOf("uploads/photo.png")).waitFor()
        assertTrue("the agent reads the photo: ${p.answer}", p.answer.orEmpty().contains("13.45"))
        assertEquals("the message carries the photo", listOf("uploads/photo.png"), p.messages().first().files)
        val refused = runCatching { pc.files.upload("notes/x.txt", "x".toByteArray()) }.isFailure
        assertTrue("a session can't upload outside uploads/", refused)

        val q = pc.agent.run("Ask me which colour I want, offering exactly two choices: red and blue. Wait for my answer, then reply with the colour only.").waitFor()
        assertEquals("the agent asks", "question", q.state)
        q.reply(null, "blue")
        q.waitFor()
        assertTrue("reply() answers: ${q.answer}", q.answer.orEmpty().lowercase().contains("blue"))

        assertTrue("runs() lists them", pc.agent.runs(10).size >= 4)
        // The live stream: one event arrives after a fresh run.
        val event: ShoalEvent = coroutineScope {
            val first = async { withTimeout(120_000) { pc.events().first() } }
            delay(3_000)
            pc.agent.run("Reply with ok.")
            first.await()
        }
        assertTrue("the stream delivered an event", event.type.isNotEmpty())
    }
}
