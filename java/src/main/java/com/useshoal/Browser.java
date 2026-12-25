package com.useshoal;

import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A computer's browser, driven from your code: the same actions Shoal's agent has. Name an element by "ref" (from
 * snapshot), "text", or "x" and "y". A stopped browser starts for an action.
 */
public final class Browser {
    /** Just above the longest wait an action may hold for on the computer (wait_for, ask_human). */
    private static final Duration ACTION_TIMEOUT = Duration.ofSeconds(130);

    private final Transport t;
    private final String path;

    Browser(Transport t, String path) {
        this.t = t;
        this.path = path;
    }

    /** { state, tabs, controller ("agent" or "person"), running_since, last_active_at, ... }. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> status() {
        return (Map<String, Object>) t.request("GET", path, null, null, null);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> start() {
        return (Map<String, Object>) t.request("POST", path + "/start", Map.of(), null, null);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> stop() {
        return (Map<String, Object>) t.request("POST", path + "/stop", Map.of(), null, null);
    }

    /** A page a person can open or embed for 10 minutes, to watch ("view") or take control ("control"). */
    public Map<String, Object> liveView(String mode) {
        return liveView(mode, null);
    }

    /**
     * The same, setting the browser's window: { width, height, mobile?, touch?, scale? }; a new viewport restarts the
     * browser. Answers { url, socket_url, token, mode, expires_at, viewport, restarted }.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> liveView(String mode, Map<String, ?> viewport) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", mode);
        if (viewport != null) body.put("viewport", viewport);
        return (Map<String, Object>) t.request("POST", path + "/live_view", body, null, null);
    }

    /** One action, such as act("click", Map.of("text", "Sign in")), answered as the browser gives it. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> act(String action, Map<String, ?> fields) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", action);
        if (fields != null) body.putAll(fields);
        return (Map<String, Object>) t.request("POST", path + "/actions", body, ACTION_TIMEOUT);
    }

    /** Go to a URL (goto is a reserved word in Java). */
    public Map<String, Object> navigate(String url) {
        return act("navigate", Map.of("url", url));
    }

    /** The page as text, each control with a ref to act on. */
    public Map<String, Object> snapshot() {
        return act("snapshot", null);
    }

    public Map<String, Object> click(Map<String, ?> target) {
        return act("click", target);
    }

    public Map<String, Object> type(String value, Map<String, ?> target, boolean submit) {
        Map<String, Object> f = new LinkedHashMap<>(target);
        f.put("value", value);
        f.put("submit", submit);
        return act("type", f);
    }

    public Map<String, Object> readText(Map<String, ?> fields) {
        return act("read_text", fields);
    }

    public Map<String, Object> tabs() {
        return act("tabs", null);
    }

    /** The page as an image's bytes. */
    public byte[] screenshot(boolean full) {
        Object data = act("screenshot", Map.of("full", full, "format", "png")).get("data");
        return Base64.getDecoder().decode(data == null ? "" : data.toString());
    }
}
