package com.useshoal;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The agent Shoal runs on a computer, with your organization's model key.
 *
 * <pre>{@code
 * pc.agent().configure(Map.of("provider", "openai", "model", "gpt-5", "wake_on", List.of("mail")));
 * System.out.println(pc.agent().ask("Summarise today's mail"));
 * }</pre>
 *
 * Settings use the API's field names: provider, model, instructions, effort, limits, wake_on, schedules, ask_before,
 * approval_timeout_secs, helpers, skills.
 */
public final class Agent {
    /** The events meant for a person, as an app shows them. A stream link for an app carries only these. */
    public static final List<String> APP_EVENTS =
            List.of("agent.said", "agent.question", "agent.needs_approval", "agent.answered", "agent.failed", "agent.sent");

    final Transport t;
    final String path;
    final String runsPath;

    Agent(Transport t, String computerPath) {
        this.t = t;
        this.path = computerPath + "/agent";
        this.runsPath = computerPath + "/runs";
    }

    /** { enabled, settings (null while off), mcp_servers }. */
    public Map<String, Object> get() {
        return new Data(t.request("GET", path, null, null, null)).m;
    }

    /** Replaces every setting and turns the agent on. provider and model are required. */
    public Map<String, Object> configure(Map<String, Object> settings) {
        return new Data(t.request("PUT", path, settings, null, null)).m;
    }

    /** Changes only the settings given; the rest stay. Turns the agent on. */
    public Map<String, Object> update(Map<String, Object> settings) {
        return new Data(t.request("PATCH", path, settings, null, true)).m;
    }

    /** Turns the agent off. Its runs stay readable. */
    public void turnOff() {
        t.request("DELETE", path, null, null, null);
    }

    /** The computer's remote MCP servers. @deprecated Use {@link Computer#mcpServers()}, the same list. */
    @Deprecated
    public List<Map<String, Object>> mcpServers() {
        return new Data(t.request("GET", path + "/mcp", null, null, null)).list("servers");
    }

    /** @deprecated Use {@link Computer#setMcpServers(List)}, the same list. */
    @Deprecated
    public List<Map<String, Object>> setMcpServers(List<Map<String, Object>> servers) {
        return new Data(t.request("PUT", path + "/mcp", Map.of("servers", servers), null, null)).list("servers");
    }

    public List<Map<String, Object>> skills() {
        return new Data(t.request("GET", path + "/skills", null, null, null)).list("skills");
    }

    /** Replaces them: each { name, description, content, enabled, always }. The agent must be on. */
    public List<Map<String, Object>> setSkills(List<Map<String, Object>> skills) {
        return new Data(t.request("PUT", path + "/skills", Map.of("skills", skills), null, null)).list("skills");
    }

    /** Starts a run and returns at once. Use {@link Run#waitFor} for the answer. */
    public Run run(String input, String continueFrom) {
        return run(input, continueFrom, List.of());
    }

    /**
     * Starts a run with files: up to 10 paths on the computer (upload them with {@link Computer#files()} first).
     * Images go to models that can see them.
     */
    public Run run(String input, List<String> files) {
        return run(input, null, files);
    }

    public Run run(String input, String continueFrom, List<String> files) {
        Map<String, Object> body = Transport.compact("input", input, "continue_from", continueFrom);
        if (files != null && !files.isEmpty()) body.put("files", files);
        return new Run(this, t.request("POST", runsPath, body, null, null));
    }

    public Run run(String input) {
        return run(input, (String) null);
    }

    /** Starts a run, waits for it and returns the answer. Throws if it fails, times out or waits for an approval. */
    public String ask(String input, Duration timeout) {
        Run r = run(input).waitFor(timeout, Duration.ofSeconds(2));
        if ("approval".equals(r.state())) throw new ShoalException("Run " + r.id() + " is waiting for an approval", 0, "approval", null);
        if ("question".equals(r.state())) throw new ShoalException("Run " + r.id() + " asked a question and waits for the answer", 0, "question", null);
        return r.answer() == null ? "" : r.answer();
    }

    public String ask(String input) {
        return ask(input, Duration.ofMinutes(10));
    }

    /** The latest runs, newest first. */
    public List<Run> runs(int limit) {
        List<Run> out = new ArrayList<>();
        for (Object o : new Data(t.request("GET", runsPath, null, Transport.compact("limit", limit), null)).list("runs")) out.add(new Run(this, o));
        return out;
    }

    public Run getRun(String id) {
        return new Run(this, t.request("GET", runsPath + "/" + Transport.enc(id), null, null, null));
    }
}
