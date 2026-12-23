package com.useshoal;

import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The organization's events as they happen, over one WebSocket the SDK keeps open. A dropped connection is made
 * again and picks up after the last event received, so nothing is missed and nothing comes twice.
 *
 * <pre>{@code
 * try (EventStream events = shoal.stream(new EventStream.Options().types("mail.received", "agent.*"))) {
 *     Map<String, Object> e;
 *     while ((e = events.next()) != null) System.out.println(e.get("type") + " " + e.get("data"));
 * }
 * }</pre>
 *
 * Each event is { id, type, agent_id, created_at, data }, as {@link Shoal#events} gives them.
 */
public final class EventStream implements AutoCloseable {
    private static final long PING_EVERY_SECS = 30; // the server answers the text "ping" with "pong"
    private static final long IDLE_LIMIT_SECS = 75; // no message for this long: the connection is gone
    private static final int SEEN_MAX = 1000; // a reconnect replays from the last event, so a few can come twice
    private static final Object CLOSED = new Object();

    /** Which events a stream receives. All are optional. */
    public static final class Options {
        String agentId;
        List<String> types;
        String after;
        Runnable onConnect;

        /** Only this agent's computer. */
        public Options agentId(String id) { agentId = id; return this; }
        /** Event types ("mail.received") or families ("agent.*"). */
        public Options types(String... t) { types = List.of(t); return this; }
        /** Start after this event id: pick up where an earlier stream stopped. */
        public Options after(String id) { after = id; return this; }
        /** Called each time the connection is made, the first time and after a reconnect. */
        public Options onConnect(Runnable r) { onConnect = r; return this; }
    }

    private final Transport t;
    private final Options o;
    private final HttpClient http = HttpClient.newBuilder().proxy(ProxySelector.getDefault()).connectTimeout(Duration.ofSeconds(15)).build();
    private final ScheduledExecutorService pinger = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread th = new Thread(r, "shoal-stream-ping");
        th.setDaemon(true);
        return th;
    });
    private final LinkedHashSet<String> seen = new LinkedHashSet<>();
    private volatile LinkedBlockingQueue<Object> inbox;
    private volatile WebSocket ws;
    private volatile boolean closed;
    private long backoffMs = 500;
    private volatile String lastEventId;

    EventStream(Transport t, Options o) {
        this.t = t;
        this.o = o == null ? new Options() : o;
        this.lastEventId = this.o.after;
        pinger.scheduleAtFixedRate(() -> {
            WebSocket w = ws;
            if (w != null) w.sendText("ping", true);
        }, PING_EVERY_SECS, PING_EVERY_SECS, TimeUnit.SECONDS);
    }

    /** The id of the last event received. */
    public String lastEventId() { return lastEventId; }

    /**
     * Waits for the next event. Returns null once the stream is closed; throws when it meets an error that trying
     * again won't fix (a revoked key, a bad filter).
     */
    public Map<String, Object> next() {
        while (!closed) {
            if (ws == null) {
                connect();
                continue;
            }
            Object item;
            try {
                item = inbox.poll(IDLE_LIMIT_SECS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                close();
                return null;
            }
            if (item == null || item == CLOSED) {
                drop(); // silent too long, or closed by the server: connect again
                if (!closed) pause();
                continue;
            }
            String text = (String) item;
            if (text.equals("pong")) continue;
            Data m;
            try {
                m = new Data(Json.parse(text));
            } catch (IllegalArgumentException e) {
                continue;
            }
            if ("hello".equals(m.str("op"))) {
                backoffMs = 500;
                if (o.onConnect != null) o.onConnect.run();
            } else if ("event".equals(m.str("op"))) {
                Map<String, Object> e = m.map("event");
                Object id = e.get("id");
                if (id == null || !seen.add(id.toString())) continue;
                if (seen.size() > SEEN_MAX) seen.remove(seen.iterator().next());
                lastEventId = id.toString();
                return e;
            }
        }
        return null;
    }

    /** Calls {@code onEvent} for each event until the stream is closed. */
    public void forEach(Consumer<Map<String, Object>> onEvent) {
        Map<String, Object> e;
        while ((e = next()) != null) onEvent.accept(e);
    }

    /** Changes what the stream receives, now and after any reconnect. */
    public synchronized void setFilter(String agentId, List<String> types) {
        o.agentId = agentId;
        o.types = types;
        WebSocket w = ws;
        if (w != null) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("op", "filter");
            m.put("agent_id", agentId);
            m.put("types", types);
            w.sendText(Json.stringify(m), true);
        }
    }

    @Override
    public void close() {
        closed = true;
        drop();
        pinger.shutdownNow();
        LinkedBlockingQueue<Object> q = inbox;
        if (q != null) q.offer(CLOSED);
    }

    private void connect() {
        Map<String, Object> body = Transport.compact("agent_id", o.agentId, "types", o.types, "after", lastEventId);
        String url;
        try {
            url = new Data(t.request("POST", "/stream", body, null, true)).str("url");
        } catch (ShoalException.Authentication | ShoalException.InvalidRequest | ShoalException.NotFound e) {
            closed = true; // a bad key or filter doesn't get better by trying again
            throw e;
        } catch (ShoalException e) {
            pause();
            return;
        }
        LinkedBlockingQueue<Object> q = new LinkedBlockingQueue<>();
        try {
            WebSocket w = http.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(15))
                    .header("User-Agent", "shoal-java/" + Shoal.VERSION)
                    .buildAsync(URI.create(url), new Listener(q))
                    .get(20, TimeUnit.SECONDS);
            inbox = q;
            ws = w;
        } catch (Exception e) {
            pause();
        }
    }

    private void drop() {
        WebSocket w = ws;
        ws = null;
        if (w != null) {
            try {
                w.sendClose(WebSocket.NORMAL_CLOSURE, "").orTimeout(2, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
            w.abort();
        }
    }

    private void pause() {
        try {
            Thread.sleep((long) (backoffMs * (0.5 + Math.random() / 2)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            closed = true;
        }
        backoffMs = Math.min(backoffMs * 2, 30_000);
    }

    /** Puts each whole text message in the queue; CLOSED when the connection ends. */
    private static final class Listener implements WebSocket.Listener {
        private final LinkedBlockingQueue<Object> q;
        private final StringBuilder part = new StringBuilder();

        Listener(LinkedBlockingQueue<Object> q) { this.q = q; }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            part.append(data);
            if (last) {
                q.offer(part.toString());
                part.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            q.offer(CLOSED);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            q.offer(CLOSED);
        }
    }

}
