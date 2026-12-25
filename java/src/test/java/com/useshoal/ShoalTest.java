package com.useshoal;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Runs against a stand-in server on localhost. No test framework: `java ShoalTest` exits 1 on a failure. */
public final class ShoalTest {
    record Call(String method, String path, String query, Object body) {}
    record Answer(int status, Object body) {}

    static int failures = 0;

    static void check(boolean ok, String what) {
        if (!ok) {
            failures++;
            System.out.println("FAIL " + what);
        }
    }

    static <T extends Throwable> T throwsLike(Class<T> type, Runnable r, String what) {
        try {
            r.run();
        } catch (Throwable e) {
            if (type.isInstance(e)) return type.cast(e);
            check(false, what + ": threw " + e);
            return null;
        }
        check(false, what + ": nothing thrown");
        return null;
    }

    /** A server that answers "METHOD /path" from routes and records calls; returns a client pointed at it. */
    static Shoal serve(Map<String, BiFunction<Call, List<Call>, Answer>> routes, List<Call> calls) throws Exception {
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = ex.getRequestURI().getPath().replaceFirst("^/api/v1", "");
            boolean bytes = "application/octet-stream".equals(ex.getRequestHeaders().getFirst("Content-Type"));
            Call c = new Call(ex.getRequestMethod(), path, ex.getRequestURI().getQuery(), body.isEmpty() ? null : bytes ? body : Json.parse(body));
            calls.add(c);
            var h = routes.get(c.method() + " " + path);
            Answer a = h == null ? new Answer(404, Map.of("error", Map.of("code", "not_found", "message", "no route"))) : h.apply(c, calls);
            byte[] out = Json.stringify(a.body()).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(a.status(), out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        return Shoal.builder().apiKey("sk_test").baseUrl("http://127.0.0.1:" + srv.getAddress().getPort() + "/api/v1").maxRetries(0).build();
    }

    static BiFunction<Call, List<Call>, Answer> fixed(int status, Object body) {
        return (c, all) -> new Answer(status, body);
    }

    static final Map<String, Object> PC = Map.of("id", "cmp_1", "agent_id", "a1", "status", "idle");

    public static void main(String[] args) throws Exception {
        // Computers, secrets, errors
        {
            List<Call> calls = new ArrayList<>();
            Shoal s = serve(Map.of(
                    "POST /computers", fixed(201, PC),
                    "PUT /computers/a1/secrets/TOKEN", fixed(200, Map.of("name", "TOKEN")),
                    "GET /computers/missing", fixed(404, Map.of("error", Map.of("code", "not_found", "message", "nope")))), calls);
            Computer pc = s.computer("a1", Map.of("blueprint", "books"));
            check("a1".equals(pc.agentId()), "agent id");
            check("books".equals(((Map<?, ?>) calls.get(0).body()).get("blueprint")), "blueprint sent");
            pc.secrets().set("TOKEN", "v");
            check("value".equals(((Map<?, ?>) calls.get(1).body()).get("kind")), "secret kind");
            throwsLike(ShoalException.NotFound.class, () -> s.getComputer("missing"), "not found");
            throwsLike(ShoalException.NotAvailable.class, pc::mcp, "mcp not ready");
        }
        // Agent: configure, MCP servers, skills, run, wait through an approval, events
        {
            List<Call> calls = new ArrayList<>();
            LinkedList<String> states = new LinkedList<>(List.of("running", "approval", "waiting"));
            Shoal s = serve(Map.of(
                    "POST /computers", fixed(200, PC),
                    "PUT /computers/a1/agent", fixed(200, Map.of("enabled", true)),
                    "PUT /computers/a1/mcp-servers", (c, all) -> new Answer(200, Map.of("servers", List.of(Map.of("name", "crm", "status", "Ready")))),
                    "PUT /computers/a1/agent/skills", (c, all) -> new Answer(200, c.body()),
                    "POST /computers/a1/runs", fixed(201, Map.of("id", "r1", "state", "queued")),
                    "GET /computers/a1/runs/r1", (c, all) -> {
                        String st = states.size() > 1 ? states.removeFirst() : states.getFirst();
                        Map<String, Object> run = new java.util.HashMap<>(Map.of("id", "r1", "state", st));
                        if (st.equals("approval")) run.put("approvals", List.of(Map.of("id", "ap1", "tool", "browser")));
                        if (st.equals("waiting")) run.put("answer", "42");
                        return new Answer(200, run);
                    },
                    "POST /computers/a1/runs/r1/approvals/ap1", fixed(200, Map.of("id", "r1", "state", "running")),
                    "GET /computers/a1/runs/r1/events", (c, all) -> new Answer(200, Map.of(
                            "events", c.query().contains("after=0") ? List.of(Map.of("seq", 1, "kind", "assistant", "text", "hi")) : List.of(),
                            "next", 1))), calls);
            Computer pc = s.computer("a1");
            Agent agent = pc.agent();
            agent.configure(Map.of("provider", "openai", "model", "m", "wake_on", List.of("mail")));
            check("openai".equals(((Map<?, ?>) calls.get(1).body()).get("provider")), "configure body");
            var servers = pc.setMcpServers(List.of(Map.of("name", "crm", "url", "https://crm.test/mcp",
                    "headers", Map.of("Authorization", "Bearer {{secret:CRM}}"))));
            check("Ready".equals(servers.get(0).get("status")), "mcp status");
            Object sentHeader = ((Map<?, ?>) ((Map<?, ?>) ((List<?>) ((Map<?, ?>) calls.get(2).body()).get("servers")).get(0)).get("headers")).get("Authorization");
            check("Bearer {{secret:CRM}}".equals(sentHeader), "secret template sent as written");
            check("style".equals(agent.setSkills(List.of(Map.of("name", "style", "content", "Be brief", "always", true))).get(0).get("name")), "skills");
            Run run = agent.run("What is 6 x 7?");
            run.waitFor(Duration.ofSeconds(5), Duration.ofMillis(1));
            check("approval".equals(run.state()), "stops for approval");
            run.approve();
            check("approve".equals(((Map<?, ?>) calls.get(calls.size() - 1).body()).get("decision")), "approve body");
            run.waitFor(Duration.ofSeconds(5), Duration.ofMillis(1));
            check("42".equals(run.answer()), "answer");
            List<Object> steps = new ArrayList<>();
            run.follow(steps::add);
            check(steps.size() == 1 && "hi".equals(((Map<?, ?>) steps.get(0)).get("text")), "follow steps");
        }
        // A question stops the wait; reply answers it
        {
            List<Call> calls = new ArrayList<>();
            LinkedList<String> states = new LinkedList<>(List.of("running", "question", "waiting"));
            Shoal s = serve(Map.of(
                    "POST /computers", fixed(200, PC),
                    "POST /computers/a1/runs", fixed(201, Map.of("id", "r1", "state", "queued")),
                    "GET /computers/a1/runs/r1", (c, all) -> {
                        String st = states.size() > 1 ? states.removeFirst() : states.getFirst();
                        Map<String, Object> run = new java.util.HashMap<>(Map.of("id", "r1", "state", st));
                        if (st.equals("question")) run.put("questions", List.of(Map.of("id", "q1", "question", "Which colour?", "choices", List.of("red", "blue"))));
                        if (st.equals("waiting")) run.put("answer", "blue");
                        return new Answer(200, run);
                    },
                    "POST /computers/a1/runs/r1/questions/q1", (c, all) -> List.of("red", "blue").contains(((Map<?, ?>) c.body()).get("answer"))
                            ? new Answer(200, Map.of("id", "r1", "state", "running"))
                            : new Answer(422, Map.of("error", Map.of("code", "refused", "message", "not one of the choices")))), calls);
            Run run = s.computer("a1").agent().run("Ask me a colour");
            run.waitFor(Duration.ofSeconds(5), Duration.ofMillis(1));
            check("question".equals(run.state()), "stops for a question");
            check(List.of("red", "blue").equals(run.questions().get(0).get("choices")), "choices");
            throwsLike(ShoalException.Refused.class, () -> run.reply("q1", "green"), "answer outside the choices");
            run.reply(null, "blue");
            check(calls.get(calls.size() - 1).path().equals("/computers/a1/runs/r1/questions/q1"), "reply path");
            run.waitFor(Duration.ofSeconds(5), Duration.ofMillis(1));
            check("blue".equals(run.answer()), "answer after reply");
        }
        // A run as a conversation
        {
            List<Call> calls = new ArrayList<>();
            List<Object> msgs = List.of(
                    Map.of("id", "r1:1", "run", "r1", "seq", 1, "from", "person", "type", "message", "text", "Book a table"),
                    Map.of("id", "r1:4", "run", "r1", "seq", 4, "from", "agent", "type", "question", "text", "Which time?",
                            "question", Map.of("id", "q1", "choices", List.of("7 pm", "8:30 pm"), "state", "answered", "answer", "8:30 pm")));
            Shoal s = serve(Map.of(
                    "POST /computers", fixed(200, PC),
                    "POST /computers/a1/runs", fixed(201, Map.of("id", "r2", "state", "waiting")),
                    "GET /computers/a1/runs/r2/messages", fixed(200, Map.of("run", Map.of("id", "r2"), "messages", msgs.subList(0, 1))),
                    "GET /computers/a1/runs/r2/conversation", fixed(200, Map.of("runs", List.of(Map.of("id", "r1"), Map.of("id", "r2")), "messages", msgs, "more", false))), calls);
            Run run = s.computer("a1").agent().run("Book a table");
            check("person".equals(run.messages().get(0).get("from")), "messages");
            Map<String, Object> convo = run.conversation();
            check(((List<?>) convo.get("runs")).size() == 2, "conversation runs");
            check("8:30 pm".equals(((Map<?, ?>) ((Map<?, ?>) ((List<?>) convo.get("messages")).get(1)).get("question")).get("answer")), "answered question");
            check(calls.get(calls.size() - 1).path().equals("/computers/a1/runs/r2/conversation"), "conversation path");
        }
        // Refusal and failed run
        {
            List<Call> calls = new ArrayList<>();
            Shoal s = serve(Map.of(
                    "POST /computers", fixed(200, PC),
                    "POST /computers/a1/runs", fixed(422, Map.of("error", Map.of("code", "refused", "message", "agent is off"))),
                    "GET /computers/a1/runs/r2", fixed(200, Map.of("id", "r2", "state", "failed", "error", "model key rejected"))), calls);
            Agent agent = s.computer("a1").agent();
            throwsLike(ShoalException.Refused.class, () -> agent.run("hi"), "refused");
            var failed = throwsLike(ShoalException.RunFailed.class, () -> agent.getRun("r2").waitFor(Duration.ofSeconds(5), Duration.ofMillis(1)), "run failed");
            check(failed != null && failed.getMessage().contains("model key rejected"), "failure reason");
        }
        // Callbacks
        {
            String body = "{\"id\":\"evt_1\",\"type\":\"mail.received\",\"org\":\"acme\",\"agent_id\":\"a1\",\"created_at\":\"2026-12-14T00:00:00Z\",\"data\":{\"x\":1}}";
            BiFunction<Long, String, String> sign = (ts, secret) -> {
                try {
                    Mac mac = Mac.getInstance("HmacSHA256");
                    mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                    return "t=" + ts + ",v1=" + HexFormat.of().formatHex(mac.doFinal((ts + "." + body).getBytes(StandardCharsets.UTF_8)));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            };
            long now = System.currentTimeMillis();
            check("mail.received".equals(Callbacks.verify(body, sign.apply(now, "whsec_test"), "whsec_test").get("type")), "good callback");
            for (String bad : new String[] {sign.apply(now, "whsec_other"), sign.apply(now - 600_000, "whsec_test"), null, "nonsense"})
                throwsLike(ShoalException.Signature.class, () -> Callbacks.verify(body, bad, "whsec_test"), "bad callback " + bad);
        }
        // JSON round trip
        Object j = Json.parse("{\"a\":[1,2.5,\"x\\n\\u00e9\",true,null],\"b\":{}}");
        check(Json.stringify(j).equals("{\"a\":[1,2.5,\"x\\né\",true,null],\"b\":{}}"), "json round trip: " + Json.stringify(j));

        // Files: upload and download, and runs and messages that carry files
        {
            List<Call> calls = new ArrayList<>();
            Shoal s = serve(Map.of(
                    "POST /computers", fixed(200, PC),
                    "PUT /computers/a1/files", fixed(201, Map.of("path", "uploads/r.png", "size", 3)),
                    "POST /computers/a1/runs", fixed(201, Map.of("id", "r1", "state", "queued")),
                    "POST /computers/a1/runs/r1/messages", fixed(200, Map.of("id", "r1", "state", "running"))), calls);
            Computer pc = s.computer("a1");
            check(((Number) pc.files().upload("uploads/r.png", "png".getBytes(StandardCharsets.UTF_8)).get("size")).intValue() == 3, "upload");
            check("png".equals(calls.get(calls.size() - 1).body()) && calls.get(calls.size() - 1).query().contains("uploads/r.png"), "upload sends the bytes");
            Run run = pc.agent().run("What is this?", List.of("uploads/r.png"));
            check(((Map<?, ?>) calls.get(calls.size() - 1).body()).get("files").equals(List.of("uploads/r.png")), "run carries files");
            run.message("", List.of("uploads/b.png"));
            check(((Map<?, ?>) calls.get(calls.size() - 1).body()).get("files").equals(List.of("uploads/b.png")), "message carries files");
        }

        // The run live: text as it is written, steps, picking up after the server's cap, stopping for an approval
        {
            int[] streams = {0};
            List<String> targets = new java.util.ArrayList<>();
            HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            srv.createContext("/", ex -> {
                String target = ex.getRequestURI().toString();
                targets.add(target + " " + ex.getRequestHeaders().getFirst("Accept"));
                String type = "application/json", body;
                if (target.contains("/events")) {
                    type = "text/event-stream";
                    body = streams[0]++ == 0
                            ? ": keep-alive\n\nevent: event\nid: 1\ndata: {\"seq\":1,\"kind\":\"input\"}\n\nevent: delta\r\ndata: {\"thread\":\"main\",\"text\":\"Hel\"}\r\n\r\nevent: delta\ndata: {\"thread\":\"main\",\"text\":\"lo\"}\n\nevent: end\ndata: {\"next\":3}\n\n"
                            : "event: event\ndata: {\"seq\":4,\"kind\":\"assistant\",\"text\":\"Hello\"}\n\nevent: event\ndata: {\"seq\":5,\"kind\":\"approval\",\"id\":\"ap1\"}\n\n: hold\n\n";
                } else if (target.contains("/runs/r1")) {
                    body = "{\"id\":\"r1\",\"state\":\"" + (streams[0] > 1 ? "approval" : "running") + "\"}";
                } else {
                    body = "{\"id\":\"cmp_1\",\"agent_id\":\"a1\"}";
                }
                byte[] out = body.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", type);
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            srv.start();
            Shoal s = Shoal.builder().apiKey("sk_test").baseUrl("http://127.0.0.1:" + srv.getAddress().getPort() + "/api/v1").maxRetries(0).build();
            Run run = s.computer("a1").agent().getRun("r1");
            StringBuilder text = new StringBuilder();
            List<String> kinds = new java.util.ArrayList<>();
            run.stream(e -> {
                if (e.isText()) text.append(e.text());
                else kinds.add(String.valueOf(e.step().get("kind")));
            });
            check(text.toString().equals("Hello"), "stream text: " + text);
            check(kinds.equals(List.of("input", "assistant", "approval")), "stream steps: " + kinds);
            check("approval".equals(run.state()), "stream ends with the run refreshed");
            List<String> st = targets.stream().filter(t -> t.contains("/events")).toList();
            check(st.get(0).contains("after=0") && st.get(0).endsWith("text/event-stream"), "stream asks for event-stream: " + st);
            check(st.get(1).contains("after=3"), "stream picks up after the cap: " + st);
            srv.stop(0);
        }

        // The browser: status, an action, a screenshot's bytes, a refusal
        {
            List<String> acts = new java.util.ArrayList<>();
            HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            srv.createContext("/", ex -> {
                String target = ex.getRequestURI().getPath();
                String in = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int status = 200;
                String body;
                if (target.endsWith("/browser")) body = "{\"state\":\"running\",\"tabs\":1,\"controller\":\"agent\"}";
                else if (target.endsWith("/browser/actions")) {
                    acts.add(in);
                    if (in.contains("\"screenshot\"")) body = "{\"format\":\"png\",\"data\":\"" + java.util.Base64.getEncoder().encodeToString("PNG!".getBytes()) + "\",\"bytes\":8}";
                    else if (in.contains("\"e9\"")) { status = 409; body = "{\"error\":{\"code\":\"stale_ref\",\"message\":\"ref e9 is gone\"}}"; }
                    else body = "{\"ok\":true}";
                } else body = "{\"id\":\"cmp_1\",\"agent_id\":\"a1\"}";
                byte[] out = body.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(status, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            srv.start();
            Shoal s = Shoal.builder().apiKey("sk_test").baseUrl("http://127.0.0.1:" + srv.getAddress().getPort() + "/api/v1").maxRetries(0).build();
            Browser b = s.computer("a1").browser();
            check("agent".equals(b.status().get("controller")), "browser status");
            b.navigate("https://example.com");
            check(new String(b.screenshot(false)).equals("PNG!"), "browser screenshot bytes");
            boolean refused = false;
            try { b.click(Map.of("ref", "e9")); } catch (ShoalException e) { refused = e.getMessage().contains("gone"); }
            check(refused, "browser refusal");
            check(acts.get(0).contains("\"navigate\"") && acts.get(0).contains("example.com"), "browser navigate body: " + acts);
            srv.stop(0);
        }

        System.out.println(failures == 0 ? "all tests passed" : failures + " failed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
