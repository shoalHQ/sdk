package com.useshoal;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/** Sends requests, retrying the ones that are safe to repeat. */
class Transport {
    final String apiKey;
    private final String base;
    private final Duration timeout;
    private final int maxRetries;
    private final HttpClient http;

    Transport(String apiKey, String base, Duration timeout, int maxRetries, HttpClient http) {
        this.apiKey = apiKey;
        this.base = base.replaceAll("/+$", "");
        this.timeout = timeout;
        this.maxRetries = maxRetries;
        this.http = http != null ? http : HttpClient.newBuilder().proxy(java.net.ProxySelector.getDefault()).connectTimeout(timeout).build();
    }

    Object request(String method, String path, Object body, Map<String, Object> query, Boolean retry) {
        byte[] payload = body == null ? null : Json.stringify(body).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return send(method, path, payload, "application/json", query, retry, false, timeout);
    }

    /** A request with its own timeout, in place of the client's: a browser action may wait on the page. */
    Object request(String method, String path, Object body, Duration within) {
        byte[] payload = body == null ? null : Json.stringify(body).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return send(method, path, payload, "application/json", null, false, false, within);
    }

    /** Sends bytes as the body, for an upload; the answer is parsed as JSON. */
    Object bytes(String method, String path, byte[] data, Map<String, Object> query) {
        return send(method, path, data, "application/octet-stream", query, null, false, timeout);
    }

    /** The answer's body as bytes, for a download. */
    byte[] raw(String method, String path, Map<String, Object> query) {
        return (byte[]) send(method, path, null, null, query, null, true, timeout);
    }

    private Object send(String method, String path, byte[] payload, String type, Map<String, Object> query, Boolean retry, boolean raw, Duration within) {
        boolean safe = retry != null ? retry : Set.of("GET", "PUT", "DELETE").contains(method);
        int attempts = safe ? maxRetries + 1 : 1;
        String url = base + path + queryString(query);
        for (int attempt = 0; ; attempt++) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(within)
                    .header("Authorization", "Bearer " + apiKey)
                    .header("User-Agent", "shoal-java/" + Shoal.VERSION);
            if (payload != null) b.header("Content-Type", type);
            b.method(method, payload == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(payload));
            HttpResponse<byte[]> res;
            try {
                res = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            } catch (IOException e) {
                if (attempt + 1 < attempts) { pause(attempt); continue; }
                throw new ShoalException.Connection("Couldn't reach Shoal: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ShoalException.Connection("Interrupted");
            }
            int status = res.statusCode();
            if ((status == 429 || status == 500 || status == 502 || status == 504) && attempt + 1 < attempts) {
                pause(attempt);
                continue;
            }
            if (status == 204) return null;
            if (raw && status < 400) return res.body();
            Object parsed = null;
            String text = res.body() == null ? null : new String(res.body(), java.nio.charset.StandardCharsets.UTF_8);
            if (text != null && !text.isEmpty()) {
                try {
                    parsed = Json.parse(text);
                } catch (IllegalArgumentException e) {
                    parsed = text;
                }
            }
            if (status >= 400) throw ShoalException.of(status, parsed);
            return parsed;
        }
    }

    /**
     * A server-sent event stream: calls {@code onFrame} with each frame's event and data, comments skipped. Return
     * true from it to close the stream early.
     */
    void sse(String path, long after, java.util.function.BiPredicate<String, String> onFrame) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + path + "?after=" + after))
                .header("Authorization", "Bearer " + apiKey)
                .header("User-Agent", "shoal-java/" + Shoal.VERSION)
                .header("Accept", "text/event-stream")
                .header("Last-Event-ID", String.valueOf(after))
                .GET()
                .build(); // no request timeout: a stream lasts as long as the run, and the server sends a comment every 15 s
        HttpResponse<java.util.stream.Stream<String>> res;
        try {
            res = http.send(req, HttpResponse.BodyHandlers.ofLines());
        } catch (IOException e) {
            throw new ShoalException.Connection("Couldn't reach Shoal: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ShoalException.Connection("Interrupted");
        }
        try (java.util.stream.Stream<String> lines = res.body()) {
            if (res.statusCode() >= 400) {
                String text = String.join("\n", (Iterable<String>) lines::iterator);
                Object parsed;
                try {
                    parsed = Json.parse(text);
                } catch (IllegalArgumentException e) {
                    parsed = text;
                }
                throw ShoalException.of(res.statusCode(), parsed);
            }
            String event = "message";
            StringBuilder data = null;
            java.util.Iterator<String> it = lines.iterator();
            while (true) {
                boolean more;
                try {
                    more = it.hasNext();
                } catch (java.io.UncheckedIOException e) {
                    throw new ShoalException.Connection("The stream from Shoal broke: " + e.getMessage());
                }
                String line = more ? it.next() : "";
                if (line.isEmpty()) {
                    if (data != null || !"message".equals(event)) {
                        if (onFrame.test(event, data == null ? "" : data.toString())) return;
                    }
                    event = "message";
                    data = null;
                    if (!more) return;
                    continue;
                }
                if (line.startsWith(":")) continue;
                int at = line.indexOf(':');
                String name = at < 0 ? line : line.substring(0, at);
                String value = at < 0 ? "" : line.substring(at + 1);
                if (value.startsWith(" ")) value = value.substring(1);
                if ("event".equals(name)) event = value;
                else if ("data".equals(name)) data = data == null ? new StringBuilder(value) : data.append('\n').append(value);
            }
        }
    }

    private static String queryString(Map<String, Object> q) {
        if (q == null || q.isEmpty()) return "";
        StringJoiner j = new StringJoiner("&", "?", "");
        j.setEmptyValue("");
        for (Map.Entry<String, Object> e : q.entrySet()) {
            if (e.getValue() == null || "".equals(e.getValue())) continue;
            j.add(enc(e.getKey()) + "=" + enc(String.valueOf(e.getValue())));
        }
        return j.toString();
    }

    private static void pause(int attempt) {
        long ms = (long) (Math.min(8000, 500L << attempt) * (0.5 + Math.random() / 2));
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** A map without its null values, in order. */
    static Map<String, Object> compact(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) if (kv[i + 1] != null) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
