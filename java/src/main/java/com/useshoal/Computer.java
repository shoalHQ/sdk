package com.useshoal;

import java.util.List;
import java.util.Map;

/** One agent's computer. Get it with {@link Shoal#computer}. */
public final class Computer {
    private final Transport t;
    private Data d;

    Computer(Transport t, Object data) {
        this.t = t;
        this.d = new Data(data);
    }

    public String id() { return d.str("id"); }
    public String agentId() { return d.str("agent_id"); }
    /** "working" when a tool ran in the last two minutes, else "idle". */
    public String status() { return d.str("status"); }
    public String blueprint() { return d.str("blueprint"); }
    public List<String> labels() { return d.list("labels"); }
    public boolean internet() { return d.bool("internet"); }
    public boolean upgradeAvailable() { return d.bool("upgrade_available"); }
    public Long storageBytes() { return d.num("storage_bytes"); }
    public Map<String, Object> metadata() { return d.map("metadata"); }
    public String mcpUrl() { return d.str("mcp_url"); }
    /** Opens this computer's MCP server and no other. */
    public String mcpKey() { return d.str("mcp_key"); }
    public String rapUrl() { return d.str("rap_url"); }
    public String createdAt() { return d.str("created_at"); }
    /** Every field as the API returned it. */
    public Map<String, Object> raw() { return d.m; }

    private String path() { return "/computers/" + Transport.enc(agentId()); }

    /** This computer's secrets. Organization-wide ones show up in list() too. */
    public Secrets secrets() { return new Secrets(t, path() + "/secrets"); }

    /** This computer's files: upload(path, data) and download(path). */
    public ComputerFiles files() { return new ComputerFiles(t, path() + "/files"); }

    /** This computer's browser: status(), start(), stop(), liveView(mode), act(action, fields) and shortcuts. */
    public Browser browser() { return new Browser(t, path() + "/browser"); }

    /** The agent Shoal runs on this computer: its settings, skills and runs. */
    public Agent agent() { return new Agent(t, path()); }

    /**
     * This computer's remote MCP servers, each with its last check. Code mode reaches them with mcp.tools() and
     * mcp.call(), whichever agent is connected, and Shoal's agent calls them too.
     */
    public List<Map<String, Object>> mcpServers() {
        return new Data(t.request("GET", path() + "/mcp-servers", null, null, null)).list("servers");
    }

    /** Replaces them: each { name, url, headers, tools }. Header values may use {{secret:NAME}}. */
    public List<Map<String, Object>> setMcpServers(List<Map<String, Object>> servers) {
        return new Data(t.request("PUT", path() + "/mcp-servers", Map.of("servers", servers), null, null)).list("servers");
    }

    /** This computer's events as they happen: see {@link Shoal#stream}. */
    public EventStream stream(EventStream.Options options) {
        return new EventStream(t, (options == null ? new EventStream.Options() : options).agentId(agentId()));
    }

    public Computer refresh() {
        d = new Data(t.request("GET", path(), null, null, null));
        return this;
    }

    /** Changes settings: internet, labels, mail_allow, metadata. */
    public Computer update(Map<String, Object> changes) {
        d = new Data(t.request("PATCH", path(), changes, null, true));
        return this;
    }

    /** Moves a computer to its blueprint's newest image. Files and data stay. */
    public Computer upgrade() {
        d = new Data(t.request("POST", path() + "/upgrade", null, null, null));
        return this;
    }

    /** Deletes the computer and everything on it. The agent id can be used again afterwards. */
    public void delete() {
        t.request("DELETE", path(), null, null, null);
    }

    /** The computer's MCP server for your agent: { url, headers }. Throws NotAvailable until it serves tools. */
    public Map<String, Object> mcp() {
        if (mcpUrl() == null || mcpUrl().isEmpty())
            throw new ShoalException.NotAvailable("This computer isn't serving tools yet. Try again in a moment.", 503, "not_available", null);
        // The computer's own key opens this computer only; give an agent that, not your API key.
        String key = mcpKey() != null ? mcpKey() : t.apiKey;
        return Map.of("url", mcpUrl(), "headers", Map.of("Authorization", "Bearer " + key), "transport", "streamable_http");
    }
}
