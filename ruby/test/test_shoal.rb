require "minitest/autorun"
require "json"
require_relative "../lib/shoal"

# Answers requests from a table of "METHOD /path" => [status, body] (or a lambda), and records each call.
class StubTransport < Shoal::Transport
  Res = Struct.new(:code, :body)
  attr_reader :calls

  def initialize(routes)
    super(api_key: "sk_test", base_url: "https://x.test/api/v1", timeout: 5, max_retries: 0)
    @routes = routes
    @calls = []
  end

  private

  def send_once(method, uri, body, bytes = nil)
    path = uri.path.sub("/api/v1", "")
    query = URI.decode_www_form(uri.query || "").to_h
    @calls << { method: method, path: path, query: query, body: body && JSON.parse(JSON.generate(body)), bytes: bytes }
    route = @routes["#{method} #{path}"] || [404, { "error" => { "code" => "not_found", "message" => "no route" } }]
    status, out = route.respond_to?(:call) ? route.call(@calls.last) : route
    Res.new(status.to_s, out.nil? ? "" : JSON.generate(out))
  end
end

class ShoalTest < Minitest::Test
  PC = { "id" => "cmp_1", "agent_id" => "a1", "status" => "idle" }.freeze

  def client(routes)
    t = StubTransport.new({ "POST /computers" => [200, PC] }.merge(routes))
    c = Shoal::Client.new(api_key: "sk_test")
    c.instance_variable_set(:@t, t)
    [c, t]
  end

  def test_computer_secrets_and_errors
    c, t = client("PUT /computers/a1/secrets/TOKEN" => [200, { "name" => "TOKEN" }],
                  "GET /computers/missing" => [404, { "error" => { "code" => "not_found", "message" => "nope" } }])
    pc = c.computer("a1", blueprint: "books")
    assert_equal "a1", pc.agent_id
    assert_equal "books", t.calls[0][:body]["blueprint"]
    pc.secrets.set("TOKEN", "v")
    assert_equal "value", t.calls[1][:body]["kind"]
    assert_raises(Shoal::NotFoundError) { c.get_computer("missing") }
    assert_raises(Shoal::NotAvailableError) { pc.mcp }
  end

  def test_agent_run_wait_approve_events
    states = %w[running approval waiting]
    c, t = client(
      "PUT /computers/a1/agent" => [200, { "enabled" => true }],
      "PUT /computers/a1/mcp-servers" => ->(call) { [200, { "servers" => call[:body]["servers"].map { |s| s.merge("status" => "Ready") } }] },
      "PUT /computers/a1/agent/skills" => ->(call) { [200, { "skills" => call[:body]["skills"] }] },
      "POST /computers/a1/runs" => [201, { "id" => "r1", "state" => "queued" }],
      "GET /computers/a1/runs/r1" => lambda { |_|
        st = states.length > 1 ? states.shift : states.first
        run = { "id" => "r1", "state" => st }
        run["approvals"] = [{ "id" => "ap1", "tool" => "browser" }] if st == "approval"
        run["answer"] = "42" if st == "waiting"
        [200, run]
      },
      "POST /computers/a1/runs/r1/approvals/ap1" => [200, { "id" => "r1", "state" => "running" }],
      "GET /computers/a1/runs/r1/events" => lambda { |call|
        [200, { "events" => call[:query]["after"] == "0" ? [{ "seq" => 1, "kind" => "assistant", "text" => "hi" }] : [], "next" => 1 }]
      }
    )
    pc = c.computer("a1")
    agent = pc.agent
    agent.configure(provider: "openai", model: "m", wake_on: ["mail"])
    assert_equal({ "provider" => "openai", "model" => "m", "wake_on" => ["mail"] }, t.calls.last[:body])
    servers = pc.set_mcp_servers([{ name: "crm", url: "https://crm.test/mcp", headers: { "Authorization" => "Bearer {{secret:CRM}}" } }])
    assert_equal "Ready", servers[0]["status"]
    assert_equal "style", agent.set_skills([{ name: "style", content: "Be brief", always: true }])[0]["name"]
    run = agent.run("What is 6 x 7?")
    run.wait(poll: 0)
    assert_equal "approval", run.state
    run.approve
    assert_equal({ "decision" => "approve" }, t.calls.last[:body])
    run.wait(poll: 0)
    assert_equal "42", run.answer
    assert_equal "hi", run.events(follow: false).first["text"]
  end

  def test_question_and_reply
    states = %w[running question waiting]
    c, t = client(
      "POST /computers/a1/runs" => [201, { "id" => "r1", "state" => "queued" }],
      "GET /computers/a1/runs/r1" => lambda { |_call|
        st = states.length > 1 ? states.shift : states.first
        run = { "id" => "r1", "state" => st }
        run["questions"] = [{ "id" => "q1", "question" => "Which colour?", "choices" => %w[red blue] }] if st == "question"
        run["answer"] = "blue" if st == "waiting"
        [200, run]
      },
      "POST /computers/a1/runs/r1/questions/q1" => lambda { |call|
        if %w[red blue].include?(call[:body][:answer] || call[:body]["answer"])
          [200, { "id" => "r1", "state" => "running" }]
        else
          [422, { "error" => { "code" => "refused", "message" => "not one of the choices" } }]
        end
      }
    )
    run = c.computer("a1").agent.run("Ask me a colour")
    run.wait(poll: 0)
    assert_equal "question", run.state
    assert_equal %w[red blue], run.questions[0]["choices"]
    assert_raises(Shoal::RefusedError) { run.reply("q1", "green") }
    run.reply(nil, "blue")
    assert_equal "/computers/a1/runs/r1/questions/q1", t.calls.last[:path]
    run.wait(poll: 0)
    assert_equal "blue", run.answer
  end

  def test_refusal_and_failed_run
    c, = client("POST /computers/a1/runs" => [422, { "error" => { "code" => "refused", "message" => "agent is off" } }],
                "GET /computers/a1/runs/r2" => [200, { "id" => "r2", "state" => "failed", "error" => "model key rejected" }])
    agent = c.computer("a1").agent
    assert_raises(Shoal::RefusedError) { agent.run("hi") }
    err = assert_raises(Shoal::RunFailedError) { agent.get_run("r2").wait(poll: 0) }
    assert_match(/model key rejected/, err.message)
  end

  def test_verify_callback
    body = '{"id":"evt_1","type":"mail.received","org":"acme","agent_id":"a1","created_at":"2026-12-14T00:00:00Z","data":{"x":1}}'
    sign = lambda do |ts, secret|
      "t=#{ts},v1=#{OpenSSL::HMAC.hexdigest("SHA256", secret, "#{ts}.#{body}")}"
    end
    now = (Time.now.to_f * 1000).to_i
    assert_equal "mail.received", Shoal.verify_callback(body, sign.call(now, "whsec_test"), "whsec_test")["type"]
    [sign.call(now, "whsec_other"), sign.call(now - 600_000, "whsec_test"), nil, "nonsense"].each do |sig|
      assert_raises(Shoal::SignatureError) { Shoal.verify_callback(body, sig, "whsec_test") }
    end
  end

  def test_run_as_conversation
    msgs = [
      { "id" => "r1:1", "run" => "r1", "seq" => 1, "from" => "person", "type" => "message", "text" => "Book a table" },
      { "id" => "r1:4", "run" => "r1", "seq" => 4, "from" => "agent", "type" => "question", "text" => "Which time?",
        "question" => { "id" => "q1", "choices" => ["7 pm", "8:30 pm"], "state" => "answered", "answer" => "8:30 pm" } }
    ]
    c, t = client(
      "POST /computers/a1/runs" => [201, { "id" => "r2", "state" => "waiting" }],
      "GET /computers/a1/runs/r2/messages" => [200, { "run" => { "id" => "r2" }, "messages" => msgs.first(1) }],
      "GET /computers/a1/runs/r2/conversation" => [200, { "runs" => [{ "id" => "r1" }, { "id" => "r2" }], "messages" => msgs, "more" => false }]
    )
    run = c.computer("a1").agent.run("Book a table")
    assert_equal "person", run.messages.first["from"]
    convo = run.conversation
    assert_equal %w[r1 r2], convo["runs"].map { |r| r["id"] }
    assert_equal "8:30 pm", convo["messages"][1]["question"]["answer"]
    assert_equal "/computers/a1/runs/r2/conversation", t.calls.last[:path]
  end

  def test_files_and_runs_with_files
    c, t = client(
      "PUT /computers/a1/files" => [201, { "path" => "uploads/r.png", "size" => 3 }],
      "POST /computers/a1/runs" => [201, { "id" => "r1", "state" => "queued" }],
      "POST /computers/a1/runs/r1/messages" => [200, { "id" => "r1", "state" => "running" }]
    )
    pc = c.computer("a1")
    assert_equal 3, pc.files.upload("uploads/r.png", "png")["size"]
    assert_equal({ "path" => "uploads/r.png" }, t.calls.last[:query])
    assert_equal "png", t.calls.last[:bytes]
    run = pc.agent.run("What is this?", files: ["uploads/r.png"])
    assert_equal({ "input" => "What is this?", "files" => ["uploads/r.png"] }, t.calls.last[:body])
    run.message(files: ["uploads/b.png"])
    assert_equal({ "input" => "", "files" => ["uploads/b.png"] }, t.calls.last[:body])
  end
end
