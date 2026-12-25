package com.useshoal;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** One run of the computer's agent. Get one with {@link Agent#run}. */
public final class Run {
    private static final Set<String> FINISHED = Set.of("waiting", "done", "failed", "cancelled");
    private final Agent agent;
    private Data d;

    Run(Agent agent, Object data) {
        this.agent = agent;
        this.d = new Data(data);
    }

    public String id() { return d.str("id"); }
    /** queued, running, approval, question, waiting (answered), failed or cancelled. */
    public String state() { return d.str("state"); }
    public String answer() { return d.str("answer"); }
    public String error() { return d.str("error"); }
    public String createdAt() { return d.str("created_at"); }
    public Map<String, Object> usage() { return d.map("usage"); }
    /** Steps waiting on a person: each { id, tool, action, args, expires_at }. */
    public List<Map<String, Object>> approvals() { return d.list("approvals"); }
    /** Questions the agent asked the person and waits on: each { id, question, choices, expires_at }. */
    public List<Map<String, Object>> questions() { return d.list("questions"); }
    public List<Map<String, Object>> helpers() { return d.list("helpers"); }
    public Map<String, Object> raw() { return d.m; }

    /** True once the run has stopped. "waiting" means it answered and can be continued. */
    public boolean finished() { return FINISHED.contains(state()); }

    private String path() { return agent.runsPath + "/" + Transport.enc(id()); }

    private Run load(Object data) {
        d = new Data(data);
        return this;
    }

    public Run refresh() {
        return load(agent.t.request("GET", path(), null, null, null));
    }

    /**
     * Waits until the run stops, or stops for a person: an approval (state "approval") or a question (state
     * "question"). Throws RunFailed if it failed or was cancelled, RunTimeout after the timeout.
     */
    public Run waitFor(Duration timeout, Duration poll) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!finished() && !"approval".equals(state()) && !"question".equals(state())) {
            if (System.nanoTime() >= deadline) throw new ShoalException.RunTimeout(this);
            try {
                Thread.sleep(poll.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ShoalException.RunTimeout(this);
            }
            refresh();
        }
        if ("failed".equals(state()) || "cancelled".equals(state())) throw new ShoalException.RunFailed(this);
        return this;
    }

    /** Waits up to ten minutes, checking every two seconds. */
    public Run waitFor() {
        return waitFor(Duration.ofMinutes(10), Duration.ofSeconds(2));
    }

    /** One page of steps after a cursor, waiting up to {@code waitSecs} (at most 25) for new ones: { events, next }. */
    public Map<String, Object> events(long after, int waitSecs) {
        return new Data(agent.t.request("GET", path() + "/events", null, Transport.compact("after", after, "wait", waitSecs), null)).m;
    }

    /** Calls {@code onStep} for each step, oldest first, until the run stops. */
    public void follow(Consumer<Map<String, Object>> onStep) {
        long after = 0;
        while (true) {
            Data page = new Data(events(after, 20));
            List<Map<String, Object>> steps = page.list("events");
            steps.forEach(onStep);
            Long next = page.num("next");
            if (next != null) after = next;
            if (steps.isEmpty()) {
                refresh();
                if (finished()) return;
            }
        }
    }

    /**
     * The run live: calls {@code on} with each step as it happens and, between them, the reply as the model writes
     * it. Text pieces aren't stored: the whole reply still arrives as an "assistant" step. Returns when the run stops
     * or waits for a person (an approval or a question), with the run refreshed.
     */
    @SuppressWarnings("unchecked")
    public Run stream(long after, Consumer<StreamEvent> on) {
        long[] cursor = {after};
        while (true) {
            boolean[] waits = {false};
            agent.t.sse(path() + "/events", cursor[0], (event, data) -> {
                Object v = data.isEmpty() ? null : Json.parse(data);
                Map<String, Object> m = v instanceof Map ? (Map<String, Object>) v : Map.of();
                Object th = m.get("thread");
                String thread = th instanceof String t && !t.isEmpty() ? t : "main";
                switch (event) {
                    case "delta" -> on.accept(new StreamEvent("text", thread, String.valueOf(m.getOrDefault("text", "")), null));
                    case "event" -> {
                        if (m.get("seq") instanceof Number n) cursor[0] = n.longValue();
                        on.accept(new StreamEvent("step", thread, "", m));
                        // A step that waits for a person: the run waits too, and the stream would idle until they answer.
                        Object kind = m.get("kind");
                        if (("approval".equals(kind) || "question".equals(kind)) && m.get("decision") == null && m.get("answer") == null) {
                            waits[0] = true;
                            return true;
                        }
                    }
                    case "end" -> {
                        if (m.get("next") instanceof Number n) cursor[0] = n.longValue();
                    }
                    default -> {}
                }
                return false;
            });
            refresh();
            if (finished() || "approval".equals(state()) || "question".equals(state())) return this;
            if (!waits[0]) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return this;
                }
            }
        }
    }

    /** The run live from its start. See {@link #stream(long, Consumer)}. */
    public Run stream(Consumer<StreamEvent> on) {
        return stream(0, on);
    }

    /** Sends the running agent a message; it reads it at its next step. */
    /**
     * This run as a conversation, oldest first: what a person should see. Each message has id, run, seq, at, from
     * ("person", "agent" or "shoal"), type ("message", "question", "approval" or "status") and text; a question or
     * approval also says how it ended. Notes to the agent, its helpers and its tool calls are left out.
     */
    public List<Map<String, Object>> messages() {
        return new Data(agent.t.request("GET", path() + "/messages", null, null, null)).list("messages");
    }

    /**
     * This run and the runs it carries on from (continued_from), oldest first, as one conversation:
     * { runs, messages, more }. more is true when earlier runs were left out.
     */
    public Map<String, Object> conversation() {
        return new Data(agent.t.request("GET", path() + "/conversation", null, null, null)).m;
    }

    public Run message(String text) {
        return message(text, List.of());
    }

    /** Sends the running agent a message with files on the computer. */
    public Run message(String text, List<String> files) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("input", text == null ? "" : text);
        if (files != null && !files.isEmpty()) body.put("files", files);
        return load(agent.t.request("POST", path() + "/messages", body, null, null));
    }

    public Run cancel() {
        return load(agent.t.request("POST", path() + "/cancel", null, null, null));
    }

    /**
     * Answers a question the agent asked (agent.question): by its id, or the only one waiting when it is null. When
     * it gave choices, the answer must be one of them. The run carries on from where it waited.
     */
    public Run reply(String question, String answer) {
        String id = question;
        if (id == null) {
            List<Map<String, Object>> waiting = questions();
            if (waiting.size() != 1)
                throw new ShoalException("Run " + id() + " has " + waiting.size() + " questions waiting; pass the id of one.");
            id = String.valueOf(waiting.get(0).get("id"));
        }
        return load(agent.t.request("POST", path() + "/questions/" + Transport.enc(id), Map.of("answer", answer), null, null));
    }

    /** Approves a waiting step: by id, or the only one waiting when id is null. */
    public Run approve(String approval, String reason) { return decide("approve", approval, reason); }
    public Run approve() { return approve(null, null); }

    public Run deny(String approval, String reason) { return decide("deny", approval, reason); }
    public Run deny() { return deny(null, null); }

    private Run decide(String decision, String approval, String reason) {
        String id = approval;
        if (id == null) {
            List<Map<String, Object>> waiting = approvals();
            if (waiting.size() != 1)
                throw new ShoalException("Run " + id() + " has " + waiting.size() + " approvals waiting; pass the id of one.");
            id = String.valueOf(waiting.get(0).get("id"));
        }
        return load(agent.t.request("POST", path() + "/approvals/" + Transport.enc(id), Transport.compact("decision", decision, "reason", reason), null, null));
    }

    /** Starts a new run that carries on from this one's conversation. */
    public Run followUp(String text) {
        return agent.run(text, id());
    }

    /** Starts a new run that carries on from this one, with files on the computer. */
    public Run followUp(String text, List<String> files) {
        return agent.run(text, id(), files);
    }
}
