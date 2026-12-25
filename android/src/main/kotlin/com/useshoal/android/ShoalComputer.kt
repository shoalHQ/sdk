package com.useshoal.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant

/** A short-lived token for one computer, made by your backend with a server SDK's `computer_session`. */
data class ComputerSession(val token: String, val expiresAt: Instant, val agentId: String, val mcpUrl: String?) {
    companion object {
        /** Reads the JSON your backend passes on: `{ token, expires_at, agent_id, mcp_url }`. */
        fun fromJson(json: String): ComputerSession {
            val o = JSONObject(json)
            return ComputerSession(
                token = o.getString("token"),
                expiresAt = Instant.parse(o.getString("expires_at")),
                agentId = o.getString("agent_id"),
                mcpUrl = if (o.isNull("mcp_url")) null else o.optString("mcp_url"),
            )
        }
    }
}

/** The events meant for a person, as an app shows them. A stream link for an app carries only these. */
val APP_EVENTS = listOf("agent.said", "agent.question", "agent.needs_approval", "agent.answered", "agent.failed", "agent.sent")

/** Asks your backend for a computer session. */
fun interface SessionSource {
    suspend fun session(): ComputerSession
}

/** An error from Shoal: the HTTP status, Shoal's code (such as `refused` or `agent_off`) and its message. */
class ShoalException(val status: Int, val code: String?, message: String) : Exception(message)

/**
 * Shoal's agent on one computer, in an Android app, with sessions your backend makes, so no API key ships in the
 * app. The agent runs on Shoal; the app follows it and answers it:
 *
 *  - [agent]: start runs, follow them, send messages, answer its questions and approvals.
 *  - [events]: what the person should see, live ([APP_EVENTS]).
 *
 * A session doesn't open the computer's MCP server: that is for an agent loop of your own, on your server.
 *
 * ```
 * val pc = ShoalComputer("agent-0042") { ComputerSession.fromJson(myApi.shoalSession()) }
 * val answer = pc.agent.ask("Summarise today's mail")
 * ```
 */
class ShoalComputer(
    val agentId: String,
    private val getSession: SessionSource,
    private val baseUrl: String = "https://dev.useshoal.com/api/v1",
    private val client: OkHttpClient = OkHttpClient(),
) {
    private val lock = Mutex()
    private var session: ComputerSession? = null
    private val path = "/computers/" + enc(agentId)

    /** Shoal's agent loop on this computer. */
    val agent = Agent()

    /** What the person should see on this computer, live, over a WebSocket kept open and reconnected. */
    fun events(after: String? = null): Flow<ShoalEvent> =
        ShoalEvents({ from ->
            val body = JSONObject().put("types", JSONArray(APP_EVENTS))
            if (from != null) body.put("after", from)
            call("POST", "/stream", body).getString("url")
        }, client).events(after)

    /** The computer's fields (without its long-lived keys). */
    suspend fun get(): JSONObject = call("GET", path, null)

    internal suspend fun current(force: Boolean = false): ComputerSession = lock.withLock {
        val s = session
        if (!force && s != null && Instant.now().plusSeconds(60).isBefore(s.expiresAt)) return s
        getSession.session().also { session = it }
    }

    /** [bytes], when given, is sent as the body in place of JSON: an upload. */
    internal fun baseUrlForStream() = baseUrl
    internal fun streamClient() = client

    internal suspend fun call(method: String, p: String, body: JSONObject?, query: String = "", bytes: ByteArray? = null): JSONObject {
        var renewed = false
        while (true) {
            val s = current()
            val req = Request.Builder()
                .url(baseUrl + p + query)
                .header("Authorization", "Bearer ${s.token}")
                .header("User-Agent", "shoal-android/0.3.10")
                .method(
                    method,
                    bytes?.toRequestBody(OCTETS)
                        ?: body?.toString()?.toRequestBody(JSON)
                        ?: if (method == "POST") "{}".toRequestBody(JSON) else null,
                )
                .build()
            val (status, text) = withContext(Dispatchers.IO) {
                client.newCall(req).execute().use { it.code to (it.body?.string() ?: "") }
            }
            // A session ends early when the computer's key is rotated: get a new one and try once more.
            if (status == 401 && !renewed) {
                renewed = true
                current(force = true)
                continue
            }
            val parsed = try {
                if (text.isBlank()) JSONObject() else JSONObject(text)
            } catch (e: Exception) {
                JSONObject()
            }
            if (status >= 400) {
                val err = parsed.optJSONObject("error")
                throw ShoalException(status, err?.optString("code"), err?.optString("message") ?: "Shoal answered $status")
            }
            return parsed
        }
    }

    inner class Agent internal constructor() {
        /** `{ enabled, settings, mcp_servers }`. */
        suspend fun get(): JSONObject = call("GET", "$path/agent", null)

        /** Starts a run and returns at once. */
        /**
         * Starts a run and returns at once. [files] are up to 10 paths on the computer, such as a photo uploaded with
         * [files]; images go to models that can see them.
         */
        suspend fun run(input: String = "", files: List<String> = emptyList(), continueFrom: String? = null): Run {
            val body = JSONObject().put("input", input)
            if (continueFrom != null) body.put("continue_from", continueFrom)
            if (files.isNotEmpty()) body.put("files", JSONArray(files))
            return Run(call("POST", "$path/runs", body))
        }

        suspend fun getRun(id: String): Run = Run(call("GET", "$path/runs/${enc(id)}", null))

        /** The latest runs, newest first. */
        suspend fun runs(limit: Int = 20): List<Run> {
            val arr = call("GET", "$path/runs", null, "?limit=$limit").optJSONArray("runs") ?: JSONArray()
            return (0 until arr.length()).map { Run(arr.getJSONObject(it)) }
        }

        /** Starts a run, waits for it and returns the answer. Throws if it fails or waits on a person. */
        suspend fun ask(input: String, timeoutMs: Long = 600_000): String {
            val r = run(input).waitFor(timeoutMs)
            if (r.state == "approval") throw ShoalException(0, "approval", "Run ${r.id} is waiting for an approval")
            if (r.state == "question") throw ShoalException(0, "question", "Run ${r.id} asked a question and waits for the answer")
            return r.answer ?: ""
        }
    }

    /** One run of the computer's agent. */
    inner class Run internal constructor(data: JSONObject) {
        var data: JSONObject = data
            private set
        val id: String get() = data.optString("id")
        /** queued, running, approval, question, waiting (answered), failed or cancelled. */
        val state: String get() = data.optString("state")
        val answer: String? get() = if (data.isNull("answer")) null else data.optString("answer")
        val error: String? get() = if (data.isNull("error")) null else data.optString("error")
        /** Steps waiting on a person: each `{ id, tool, action, args, expires_at }`. */
        val approvals: List<JSONObject>
            get() = data.optJSONArray("approvals")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } } ?: emptyList()
        /** Questions it asked the person and waits on: each `{ id, question, choices, expires_at }`. */
        val questions: List<JSONObject>
            get() = data.optJSONArray("questions")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } } ?: emptyList()
        /** True once the run has stopped. "waiting" means it answered and can be continued. */
        val finished: Boolean get() = state in setOf("waiting", "done", "failed", "cancelled")

        private val runPath get() = "$path/runs/${enc(id)}"

        suspend fun refresh(): Run = apply { data = call("GET", runPath, null) }

        /**
         * The run live: each step as it happens and, between them, the reply as the model writes it. Text pieces
         * aren't stored: the whole reply still arrives as an "assistant" step. Ends when the run stops or waits for a
         * person (an approval or a question), with this run refreshed.
         */
        fun stream(after: Long = 0): Flow<StreamEvent> = kotlinx.coroutines.flow.flow {
            var cursor = after
            while (true) {
                var waits = false
                sse("$runPath/events", cursor) { event, data ->
                    val v = runCatching { JSONObject(data.ifEmpty { "{}" }) }.getOrDefault(JSONObject())
                    val thread = v.optString("thread").ifEmpty { "main" }
                    when (event) {
                        "delta" -> emit(StreamEvent.Text(thread, v.optString("text")))
                        "event" -> {
                            if (v.has("seq")) cursor = v.optLong("seq", cursor)
                            emit(StreamEvent.Step(thread, v))
                            // A step that waits for a person: the run waits too, and the stream would idle until they answer.
                            val kind = v.optString("kind")
                            if ((kind == "approval" || kind == "question") && v.isNull("decision") && v.isNull("answer")) {
                                waits = true
                                return@sse true
                            }
                        }
                        "end" -> if (v.has("next")) cursor = v.optLong("next", cursor)
                    }
                    false
                }
                refresh()
                if (finished || state == "approval" || state == "question") return@flow
                if (!waits) delay(500)
            }
        }

        /** Waits until the run stops, or stops for a person (an approval or a question). Throws if it failed or was cancelled. */
        suspend fun waitFor(timeoutMs: Long = 600_000, pollMs: Long = 2_000): Run {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!finished && state != "approval" && state != "question") {
                if (System.currentTimeMillis() > deadline) throw ShoalException(0, "timeout", "Run $id was still $state when the wait ended")
                delay(pollMs)
                refresh()
            }
            if (state == "failed" || state == "cancelled") throw ShoalException(0, state, "Run $id $state" + (error?.let { ": $it" } ?: ""))
            return this
        }

        /** One page of steps after a cursor, waiting up to [waitSecs] (at most 25) for new ones: `{ events, next }`. */
        suspend fun steps(after: Long = 0, waitSecs: Int = 0): JSONObject =
            call("GET", "$runPath/events", null, "?after=$after&wait=$waitSecs")

        /** This run as a conversation, oldest first: what a person should see. Notes to the agent, its helpers and its tool calls are left out. */
        suspend fun messages(): List<ConversationMessage> =
            ConversationMessage.list(call("GET", "$runPath/messages", null).optJSONArray("messages"))

        /** This run and the runs it carries on from (`continued_from`), oldest first, as one conversation. */
        suspend fun conversation(): Conversation {
            val o = call("GET", "$runPath/conversation", null)
            val runs = o.optJSONArray("runs")
            return Conversation(
                runs = List(runs?.length() ?: 0) { runs!!.getJSONObject(it) },
                messages = ConversationMessage.list(o.optJSONArray("messages")),
                more = o.optBoolean("more"),
            )
        }

        /** Sends the running agent a message; it reads it at its next step. */
        suspend fun message(text: String = "", files: List<String> = emptyList()): Run = apply {
            val body = JSONObject().put("input", text)
            if (files.isNotEmpty()) body.put("files", JSONArray(files))
            data = call("POST", "$runPath/messages", body)
        }

        suspend fun cancel(): Run = apply { data = call("POST", "$runPath/cancel", null) }

        /**
         * Answers a question it asked (agent.question): by id, or the only one waiting when [question] is null. When
         * it gave choices, the answer must be one of them. The run carries on from where it waited.
         */
        suspend fun reply(question: String?, answer: String): Run {
            val id = question ?: questions.singleOrNull()?.optString("id")
                ?: throw ShoalException(0, "invalid_request", "Run ${this.id} has ${questions.size} questions waiting; pass the id of one.")
            data = call("POST", "$runPath/questions/${enc(id)}", JSONObject().put("answer", answer))
            return this
        }

        /** Approves a waiting step: by id, or the only one waiting when [approval] is null. */
        suspend fun approve(approval: String? = null, reason: String? = null): Run = decide("approve", approval, reason)

        suspend fun deny(approval: String? = null, reason: String? = null): Run = decide("deny", approval, reason)

        private suspend fun decide(decision: String, approval: String?, reason: String?): Run {
            val id = approval ?: approvals.singleOrNull()?.optString("id")
                ?: throw ShoalException(0, "invalid_request", "Run ${this.id} has ${approvals.size} approvals waiting; pass the id of one.")
            val body = JSONObject().put("decision", decision)
            if (reason != null) body.put("reason", reason)
            data = call("POST", "$runPath/approvals/${enc(id)}", body)
            return this
        }

        /** Starts a new run that carries on from this one's conversation. */
        suspend fun followUp(text: String = "", files: List<String> = emptyList()): Run = agent.run(text, files, id)
    }

    /** Upload a file for the agent, such as a photo the person took. A session writes under uploads/ only. */
    val files = Files()

    inner class Files internal constructor() {
        /** Writes [data] to [path] (under uploads/), up to 25 MB; then hand the path to `agent.run(..., files = ...)`. */
        suspend fun upload(path: String, data: ByteArray): JSONObject = call("PUT", this@ShoalComputer.path + "/files", null, "?path=${enc(path)}", data)
    }

    /** The computer's browser: see it, and hand the person its live view, to watch the agent or take over for a login. */
    val browser = Browser()

    inner class Browser internal constructor() {
        /** `{state, tabs, controller ("agent" or "person"), ...}`. */
        suspend fun status(): JSONObject = call("GET", this@ShoalComputer.path + "/browser", null)

        /**
         * A page to open or embed in a WebView for 10 minutes: [mode] "view" to watch, "control" to take over.
         * `{url, socket_url, token, mode, expires_at, viewport, restarted}`. A [viewport] (`{width, height, mobile}`) sets
         * the browser's window and restarts the browser when it changes.
         */
        suspend fun liveView(mode: String = "view", viewport: JSONObject? = null): JSONObject {
            val body = JSONObject().put("mode", mode)
            if (viewport != null) body.put("viewport", viewport)
            return call("POST", this@ShoalComputer.path + "/browser/live_view", body)
        }

        /** The open tabs: `{tabs: [{tab, url, title}]}`. Driving the browser while in control goes through the live view page. */
        suspend fun tabs(): JSONObject =
            call("POST", this@ShoalComputer.path + "/browser/actions", JSONObject().put("action", "tabs"))
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        val OCTETS = "application/octet-stream".toMediaType()
        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}


/** One entry of a run shown as a conversation. [from] is "person", "agent" or "shoal"; [type] is "message", "question", "approval" or "status"; [text] is always set. */
data class ConversationMessage(
    val id: String,
    val run: String,
    val seq: Long,
    val at: String?,
    val from: String,
    val type: String,
    val text: String,
    val question: Question?,
    val approval: Approval?,
    /** On a person's message: the paths of the files it handed the agent, such as a photo. */
    val files: List<String> = emptyList(),
) {
    /** A question it asked: [state] is "waiting", "answered" or "expired". */
    data class Question(val id: String, val choices: List<String>?, val state: String, val answer: String?)

    /** A step it asked to take: [state] is "waiting", "approved", "denied" or "expired". */
    data class Approval(val id: String, val tool: String?, val action: String?, val state: String)

    companion object {
        private fun JSONObject.str(k: String): String? = if (isNull(k)) null else optString(k, null)

        fun from(o: JSONObject): ConversationMessage {
            val q = o.optJSONObject("question")
            val a = o.optJSONObject("approval")
            return ConversationMessage(
                id = o.optString("id"),
                run = o.optString("run"),
                seq = o.optLong("seq"),
                at = o.str("at"),
                from = o.optString("from"),
                type = o.optString("type"),
                text = o.optString("text"),
                question = q?.let {
                    val c = it.optJSONArray("choices")
                    Question(it.optString("id"), c?.let { arr -> List(arr.length()) { i -> arr.getString(i) } }, it.optString("state"), it.str("answer"))
                },
                approval = a?.let { Approval(it.optString("id"), it.str("tool"), it.str("action"), it.optString("state")) },
                files = o.optJSONArray("files")?.let { arr -> List(arr.length()) { i -> arr.getString(i) } } ?: emptyList(),
            )
        }

        fun list(a: JSONArray?): List<ConversationMessage> = List(a?.length() ?: 0) { from(a!!.getJSONObject(it)) }
    }
}

/** A run and the runs it carries on from, oldest first. [more] is true when earlier runs were left out. */
data class Conversation(val runs: List<JSONObject>, val messages: List<ConversationMessage>, val more: Boolean)
