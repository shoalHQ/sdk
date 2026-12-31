package com.useshoal;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The Shoal API: give each of your AI agents its own computer.
 *
 * <pre>{@code
 * Shoal shoal = Shoal.builder().build();                   // reads SHOAL_API_KEY
 * Computer pc = shoal.computer("agent-0042", Map.of("blueprint", "bookkeeper"));
 * }</pre>
 *
 * No dependencies beyond the JDK (17 or later). Safe to share between threads.
 */
public final class Shoal {
    public static final String VERSION = "0.3.10";
    public static final String DEFAULT_BASE_URL = "https://dev.useshoal.com/api/v1";

    private final Transport t;
    /** Secrets for every computer in the organization. */
    public final Secrets secrets;

    private Shoal(Transport t) {
        this.t = t;
        this.secrets = new Secrets(t, "/secrets");
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Builds a client; every setting has a default. */
    public static final class Builder {
        private String apiKey = System.getenv("SHOAL_API_KEY");
        private String baseUrl = System.getenv("SHOAL_BASE_URL") != null ? System.getenv("SHOAL_BASE_URL") : DEFAULT_BASE_URL;
        private Duration timeout = Duration.ofSeconds(30);
        private int maxRetries = 2;
        private HttpClient http;

        public Builder apiKey(String k) { apiKey = k; return this; }
        public Builder baseUrl(String u) { baseUrl = u; return this; }
        public Builder timeout(Duration d) { timeout = d; return this; }
        /** Retries for requests that are safe to repeat. Default 2. */
        public Builder maxRetries(int n) { maxRetries = n; return this; }
        public Builder httpClient(HttpClient h) { http = h; return this; }

        public Shoal build() {
            if (apiKey == null || apiKey.isEmpty())
                throw new ShoalException("Pass apiKey or set SHOAL_API_KEY. Create a key in the dashboard under Settings → API keys.");
            return new Shoal(new Transport(apiKey, baseUrl, timeout, maxRetries, http));
        }
    }

    /**
     * The computer for this agent id. The first call creates it with these options (blueprint, labels,
     * internet, mail_allow, metadata); every later call returns the same computer unchanged.
     */
    public Computer computer(String agentId, Map<String, Object> options) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("agent_id", agentId);
        if (options != null) body.putAll(options);
        return new Computer(t, t.request("POST", "/computers", body, null, true));
    }

    public Computer computer(String agentId) {
        return computer(agentId, null);
    }

    /** The computer for this agent id, without creating one. Throws NotFound. */
    public Computer getComputer(String agentId) {
        return new Computer(t, t.request("GET", "/computers/" + Transport.enc(agentId), null, null, null));
    }

    /** Every computer, in agent id order; with a label, only those that carry it. */
    public List<Computer> computers(String label) {
        List<Computer> out = new ArrayList<>();
        String after = null;
        do {
            Data page = new Data(t.request("GET", "/computers", null, Transport.compact("label", label, "limit", 100, "after", after), null));
            for (Object o : page.list("data")) out.add(new Computer(t, o));
            after = page.str("next");
        } while (after != null && !after.isEmpty());
        return out;
    }

    /**
     * Events as they happen, over a WebSocket the SDK keeps open and reconnects: see {@link EventStream}.
     */
    public EventStream stream(EventStream.Options options) {
        return new EventStream(t, options);
    }

    public EventStream stream() {
        return stream(new EventStream.Options());
    }

    /**
     * A short-lived token for one computer, to hand to an app: it can use the computer's MCP server, drive its agent and open its live events, and nothing else in the organization. Returns { token, expires_at, agent_id, mcp_url }. ttlSecs is 60 to 86400.
     */
    public Map<String, Object> computerSession(String agentId, int ttlSecs) {
        return new Data(t.request("POST", "/computers/" + Transport.enc(agentId) + "/sessions", Map.of("ttl_secs", ttlSecs), null, null)).m;
    }

    /**
     * A connect link for live events, good for one minute, to hand to an app or browser: { url, expires_at }. The
     * app opens it with the mobile or browser SDK and never sees your key. The agent and types are signed into the
     * link, so it can never receive more. Any argument may be null.
     */
    public Map<String, Object> streamLink(String agentId, List<String> types, String after) {
        return new Data(t.request("POST", "/stream", Transport.compact("agent_id", agentId, "types", types, "after", after), null, true)).m;
    }

    /** One page of events, newest first: { data, next }. Pass next as before for the following page. */
    public Map<String, Object> events(String agentId, String type, String before, int limit) {
        return new Data(t.request("GET", "/events", null, Transport.compact("agent_id", agentId, "type", type, "before", before, "limit", limit), null)).m;
    }

    /** A month's usage and cost. month is YYYY-MM (null for this month); by is null, "day" or "computer". */
    public Map<String, Object> usage(String month, String by) {
        return new Data(t.request("GET", "/usage", null, Transport.compact("month", month, "by", by), null)).m;
    }

    public List<Map<String, Object>> invoices() {
        return new Data(t.request("GET", "/invoices", null, null, null)).list("data");
    }

    public List<Map<String, Object>> blueprints() {
        return new Data(t.request("GET", "/blueprints", null, null, null)).list("data");
    }

    public Map<String, Object> blueprint(String slug) {
        return new Data(t.request("GET", "/blueprints/" + Transport.enc(slug), null, null, null)).m;
    }

    /** Creates or updates a blueprint: description, tools, internet, mail_allow and secret_names. */
    public Map<String, Object> putBlueprint(String slug, Map<String, Object> spec) {
        return new Data(t.request("PUT", "/blueprints/" + Transport.enc(slug), spec, null, null)).m;
    }
}
