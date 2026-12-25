require "minitest/autorun"
require "json"
require "socket"
require_relative "../lib/shoal"

# A tiny HTTP server on this machine: answers each request with the first matching [path suffix, status, type, body].
class TinyServer
  attr_reader :requests, :port

  def initialize(&answer)
    @server = TCPServer.new("127.0.0.1", 0)
    @port = @server.addr[1]
    @requests = []
    @thread = Thread.new do
      loop do
        sock = @server.accept
        head = +""
        head << sock.gets.to_s until head.end_with?("\r\n\r\n")
        line, *headers = head.split("\r\n")
        _, target = line.split(" ")
        req = { target: target, headers: headers.map { |h| h.split(": ", 2) }.to_h { |k, v| [k.downcase, v] } }
        @requests << req
        status, type, body = answer.call(req)
        sock.write("HTTP/1.1 #{status} X\r\nContent-Type: #{type}\r\nContent-Length: #{body.bytesize}\r\nConnection: close\r\n\r\n#{body}")
        sock.close
      end
    end
  end

  def close
    @thread.kill
    @server.close
  end
end

class StreamTest < Minitest::Test
  def test_stream_text_steps_resume_and_approval
    n = 0
    srv = TinyServer.new do |req|
      if req[:target].include?("/events")
        n += 1
        if n == 1
          [200, "text/event-stream", ": keep-alive\n\nevent: event\nid: 1\ndata: {\"seq\":1,\"kind\":\"input\"}\n\n" \
                                      "event: delta\r\ndata: {\"thread\":\"main\",\"text\":\"Hel\"}\r\n\r\n" \
                                      "event: delta\ndata: {\"thread\":\"main\",\"text\":\"lo\"}\n\nevent: end\ndata: {\"next\":3}\n\n"]
        else
          [200, "text/event-stream", "event: event\ndata: {\"seq\":4,\"kind\":\"assistant\",\"text\":\"Hello\"}\n\n" \
                                      "event: event\ndata: {\"seq\":5,\"kind\":\"approval\",\"id\":\"ap1\"}\n\n"]
        end
      elsif req[:target].include?("/runs/r1")
        [200, "application/json", JSON.generate({ id: "r1", state: n > 1 ? "approval" : "running" })]
      else
        [200, "application/json", JSON.generate({ id: "cmp_1", agent_id: "a1" })]
      end
    end
    c = Shoal::Client.new(api_key: "sk_test", base_url: "http://127.0.0.1:#{srv.port}/api/v1", max_retries: 0)
    pc = c.computer("a1")
    run = pc.agent.get_run("r1")
    out = run.stream.to_a
    assert_equal "Hello", out.select { |e| e.type == "text" }.map(&:text).join
    assert_equal %w[input assistant approval], out.select { |e| e.type == "step" }.map { |e| e.step["kind"] }
    assert_equal "approval", run.state
    streams = srv.requests.select { |r| r[:target].include?("/events") }
    assert_equal "text/event-stream", streams[0][:headers]["accept"]
    assert_includes streams[1][:target], "after=3"
  ensure
    srv&.close
  end

  def test_stream_refused
    srv = TinyServer.new do |req|
      if req[:target].include?("/events")
        [429, "application/json", JSON.generate({ error: { code: "too_many_streams", message: "too many" } })]
      else
        [200, "application/json", JSON.generate({ id: "r1", state: "running", agent_id: "a1" })]
      end
    end
    c = Shoal::Client.new(api_key: "sk_test", base_url: "http://127.0.0.1:#{srv.port}/api/v1", max_retries: 0)
    run = c.computer("a1").agent.get_run("r1")
    assert_raises(Shoal::Error) { run.stream.to_a }
  ensure
    srv&.close
  end
end

class BrowserTest < Minitest::Test
  def test_browser
    acts = []
    srv = TinyServer.new do |req|
      if req[:target].end_with?("/browser")
        [200, "application/json", JSON.generate({ state: "running", tabs: 1, controller: "agent" })]
      elsif req[:target].include?("/browser/actions")
        acts << req[:target]
        [200, "application/json", JSON.generate({ format: "png", data: ["PNG!"].pack("m0"), bytes: 8 })]
      else
        [200, "application/json", JSON.generate({ id: "cmp_1", agent_id: "a1" })]
      end
    end
    c = Shoal::Client.new(api_key: "sk_test", base_url: "http://127.0.0.1:#{srv.port}/api/v1", max_retries: 0)
    b = c.computer("a1").browser
    assert_equal "agent", b.status["controller"]
    assert_equal "PNG!", b.screenshot
    assert_equal 1, acts.size
  ensure
    srv&.close
  end
end
