package com.useshoal.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** One piece of a live run ([ShoalComputer.Run.stream]). The main agent's thread is "main"; a helper's is its id. */
sealed class StreamEvent {
    abstract val thread: String

    /** A piece of the reply as the model writes it. */
    data class Text(override val thread: String, val text: String) : StreamEvent()

    /** A whole step, as [ShoalComputer.Run.steps] gives it. */
    data class Step(override val thread: String, val step: JSONObject) : StreamEvent()
}

/** One frame's event and data, or null for a frame of comments only. */
internal fun sseFrame(lines: List<String>): Pair<String, String>? {
    var event = "message"
    val data = mutableListOf<String>()
    for (line in lines) {
        if (line.isEmpty() || line.startsWith(":")) continue
        val at = line.indexOf(':')
        val name = if (at < 0) line else line.substring(0, at)
        val value = (if (at < 0) "" else line.substring(at + 1)).removePrefix(" ")
        when (name) {
            "event" -> event = value
            "data" -> data += value
        }
    }
    return if (data.isEmpty() && event == "message") null else event to data.joinToString("\n")
}

/**
 * A server-sent event stream: calls [onFrame] with each frame's event and data; return true from it to close the
 * stream. Runs on the IO dispatcher.
 */
internal suspend fun ShoalComputer.sse(p: String, after: Long, onFrame: suspend (String, String) -> Boolean) {
    var renewed = false
    while (true) {
        val s = current()
        val req = Request.Builder()
            .url("${baseUrlForStream()}$p?after=$after")
            .header("Authorization", "Bearer ${s.token}")
            .header("User-Agent", "shoal-android/0.3.10")
            .header("Accept", "text/event-stream")
            .header("Last-Event-ID", after.toString())
            .build()
        // A stream lasts as long as the run: the server ends it within ten minutes and sends a comment every 15 s.
        val streaming = streamClient().newBuilder().readTimeout(60, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS).build()
        val res = withContext(Dispatchers.IO) { streaming.newCall(req).execute() }
        try {
            if (res.code == 401 && !renewed) {
                renewed = true
                current(force = true)
                continue
            }
            if (res.code >= 400) {
                val text = withContext(Dispatchers.IO) { res.body?.string().orEmpty() }
                val err = runCatching { JSONObject(text).optJSONObject("error") }.getOrNull()
                throw ShoalException(res.code, err?.optString("code"), err?.optString("message") ?: "Shoal answered ${res.code}")
            }
            val source = res.body?.source() ?: return
            val lines = mutableListOf<String>()
            while (true) {
                val line = withContext(Dispatchers.IO) { source.readUtf8Line() } ?: break
                val l = line.removeSuffix("\r")
                if (l.isEmpty()) {
                    val f = sseFrame(lines)
                    lines.clear()
                    if (f != null && onFrame(f.first, f.second)) return
                } else {
                    lines += l
                }
            }
            sseFrame(lines)?.let { onFrame(it.first, it.second) }
            return
        } finally {
            res.close()
        }
    }
}
