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

/** Asks your backend for a computer session. */
fun interface SessionSource {
    suspend fun session(): ComputerSession
}

/** An error from Shoal: the HTTP status, Shoal's code (such as `refused` or `agent_off`) and its message. */
class ShoalException(val status: Int, val code: String?, message: String) : Exception(message)

/** The computer's MCP server for an agent of your own. The header carries the current session. */
data class McpConfig(val url: String, val headers: Map<String, String>)

/**
 * One computer in an Android app, with sessions your backend makes, so no API key ships in the app. It can use
 * the computer two ways, and see what happens on it:
 *
 *  - [agent]: Shoal's agent loop on the computer: run, ask, follow steps, send messages, answer approvals.
 *  - [mcp]: the computer's MCP server, for an agent of your own.
 *  - [events]: the computer's live events.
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

    /** The computer's MCP server, with the current session. Call again when the session nears its end. */
    suspend fun mcp(): McpConfig {
        val s = current()
        return McpConfig(s.mcpUrl ?: "$baseUrl$path/mcp", mapOf("Authorization" to "Bearer ${s.token}"))
    }

    /** The computer's live events, over a WebSocket kept open and reconnected. */
    fun events(after: String? = null): Flow<ShoalEvent> =
        ShoalEvents({ from ->
            val body = JSONObject()
            if (from != null) body.put("after", from)
            call("POST", "/stream", body).getString("url")
        }, client).events(after)

    /** The computer's fields (without its long-lived keys). */
    suspend fun get(): JSONObject = call("GET", path, null)

    private suspend fun current(force: Boolean = false): ComputerSession = lock.withLock {
        val s = session
        if (!force && s != null && Instant.now().plusSeconds(60).isBefore(s.expiresAt)) return s
        getSession.session().also { session = it }
    }

    internal suspend fun call(method: String, p: String, body: JSONObject?, query: String = ""): JSONObject {
        var renewed = false
        while (true) {
            val s = current()
            val req = Request.Builder()
                .url(baseUrl + p + query)
                .header("Authorization", "Bearer ${s.token}")
                .header("User-Agent", "shoal-android/0.3.0")
                .method(method, body?.toString()?.toRequestBody(JSON) ?: if (method == "POST") "{}".toRequestBody(JSON) else null)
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
        suspend fun run(input: String, continueFrom: String? = null): Run {
            val body = JSONObject().put("input", input)
            if (continueFrom != null) body.put("continue_from", continueFrom)
            return Run(call("POST", "$path/runs", body))
        }

        suspend fun getRun(id: String): Run = Run(call("GET", "$path/runs/${enc(id)}", null))

        /** The latest runs, newest first. */
        suspend fun runs(limit: Int = 20): List<Run> {
            val arr = call("GET", "$path/runs", null, "?limit=$limit").optJSONArray("runs") ?: JSONArray()
            return (0 until arr.length()).map { Run(arr.getJSONObject(it)) }
        }

        /** Starts a run, waits for it and returns the answer. Throws if it fails or waits on an approval. */
        suspend fun ask(input: String, timeoutMs: Long = 600_000): String {
            val r = run(input).waitFor(timeoutMs)
            if (r.state == "approval") throw ShoalException(0, "approval", "Run ${r.id} is waiting for an approval")
            return r.answer ?: ""
        }
    }

    /** One run of the computer's agent. */
    inner class Run internal constructor(data: JSONObject) {
        var data: JSONObject = data
            private set
        val id: String get() = data.optString("id")
        /** queued, running, approval, waiting (answered), failed or cancelled. */
        val state: String get() = data.optString("state")
        val answer: String? get() = if (data.isNull("answer")) null else data.optString("answer")
        val error: String? get() = if (data.isNull("error")) null else data.optString("error")
        /** Steps waiting on a person: each `{ id, tool, action, args, expires_at }`. */
        val approvals: List<JSONObject>
            get() = data.optJSONArray("approvals")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } } ?: emptyList()
        /** True once the run has stopped. "waiting" means it answered and can be continued. */
        val finished: Boolean get() = state in setOf("waiting", "done", "failed", "cancelled")

        private val runPath get() = "$path/runs/${enc(id)}"

        suspend fun refresh(): Run = apply { data = call("GET", runPath, null) }

        /** Waits until the run stops, or stops for an approval. Throws if it failed or was cancelled. */
        suspend fun waitFor(timeoutMs: Long = 600_000, pollMs: Long = 2_000): Run {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!finished && state != "approval") {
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

        /** Sends the running agent a message; it reads it at its next step. */
        suspend fun message(text: String): Run = apply { data = call("POST", "$runPath/messages", JSONObject().put("input", text)) }

        suspend fun cancel(): Run = apply { data = call("POST", "$runPath/cancel", null) }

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
        suspend fun followUp(text: String): Run = agent.run(text, id)
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}
