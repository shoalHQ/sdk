module Shoal
  DEFAULT_BASE_URL = "https://dev.useshoal.com/api/v1".freeze

  # The Shoal API.
  #
  #   shoal = Shoal::Client.new                   # reads SHOAL_API_KEY
  #   pc = shoal.computer("agent-0042", blueprint: "bookkeeper")
  class Client
    # Organization-wide secrets: every computer can use them.
    attr_reader :secrets, :blueprints

    def initialize(api_key: nil, base_url: nil, timeout: 30, max_retries: 2)
      key = api_key || ENV["SHOAL_API_KEY"]
      raise Error, "Pass api_key or set SHOAL_API_KEY. Create a key in the dashboard under Settings → API keys." if key.nil? || key.empty?

      @t = Transport.new(api_key: key, base_url: base_url || ENV["SHOAL_BASE_URL"] || DEFAULT_BASE_URL,
                         timeout: timeout, max_retries: max_retries)
      @secrets = Secrets.new(@t, "/secrets")
      @blueprints = Blueprints.new(@t)
    end

    # The computer for this agent id. The first call creates it with these options; every later call returns the
    # same computer unchanged. Use Computer#update to change it.
    def computer(agent_id, blueprint: nil, size: nil, labels: nil, internet: nil, stop_when_idle: nil, metadata: nil)
      body = Shoal.compact(agent_id: agent_id, blueprint: blueprint, size: size, labels: labels, internet: internet,
                           stop_when_idle: stop_when_idle, metadata: metadata)
      Computer.new(@t, @t.request("POST", "/computers", body: body, retry_safe: true))
    end

    # The computer for this agent id, without creating one. Raises NotFoundError.
    def get_computer(agent_id)
      Computer.new(@t, @t.request("GET", "/computers/#{Shoal.seg(agent_id)}"))
    end

    # Every computer, in agent id order; with label, only those that carry it.
    def computers(label: nil, page_size: 100)
      return enum_for(:computers, label: label, page_size: page_size) unless block_given?

      after = nil
      loop do
        page = @t.request("GET", "/computers", query: { label: label, limit: page_size, after: after })
        page["data"].each { |d| yield Computer.new(@t, d) }
        break unless page["next"]

        after = page["next"]
      end
    end

    # Events, newest first. Stops after limit events if given.
    def events(agent_id: nil, type: nil, limit: nil, page_size: 100)
      return enum_for(:events, agent_id: agent_id, type: type, limit: limit, page_size: page_size) unless block_given?

      before = nil
      seen = 0
      loop do
        page = @t.request("GET", "/events", query: { agent_id: agent_id, type: type, before: before, limit: page_size })
        page["data"].each do |e|
          yield e
          seen += 1
          return if limit && seen >= limit
        end
        break unless page["next"]

        before = page["next"]
      end
    end

    # Events as they happen, over a WebSocket the SDK keeps open: see Stream. With a block, runs it for each
    # event until the stream is closed; without one, returns the Stream (call #each on it).
    # types names event types ("mail.received") or families ("agent.*"); after, an event id to start after.
    def stream(agent_id: nil, types: nil, after: nil, on_connect: nil, &block)
      s = Stream.new(@t, agent_id: agent_id, types: types, after: after, on_connect: on_connect)
      block ? s.each(&block) : s
    end

    # A short-lived token for one computer, to hand to an app: it can use the computer's MCP server, drive its agent and open its live events, and nothing else in the organization.
    # Returns {"token", "expires_at", "agent_id", "mcp_url"}. ttl_secs is 60 to 86400.
    def computer_session(agent_id, ttl_secs: 3600)
      @t.request("POST", "/computers/#{Shoal.seg(agent_id)}/sessions", body: { ttl_secs: ttl_secs })
    end

    # A connect link for live events, good for one minute, to hand to an app or browser: {"url", "expires_at"}.
    # The app opens it with the mobile or browser SDK and never sees your key. The agent and types are signed into
    # the link, so it can never receive more.
    def stream_link(agent_id: nil, types: nil, after: nil)
      @t.request("POST", "/stream", body: Shoal.compact(agent_id: agent_id, types: types, after: after), retry_safe: true)
    end

    # A month's usage and cost (YYYY-MM; this month by default). by is nil, "day" or "computer".
    def usage(month = nil, by: nil)
      @t.request("GET", "/usage", query: { month: month, by: by })
    end

    def invoices
      @t.request("GET", "/invoices")["data"]
    end
  end
end
