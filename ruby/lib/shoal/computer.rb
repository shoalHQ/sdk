module Shoal
  # Secrets by name. Values go in and are never returned.
  class Secrets
    def initialize(transport, base)
      @t = transport
      @base = base
    end

    # kind is "value" or "totp".
    def set(name, value, kind: "value")
      @t.request("PUT", "#{@base}/#{Shoal.seg(name)}", body: { value: value, kind: kind })
    end

    def list
      @t.request("GET", @base)["data"]
    end

    def delete(name)
      @t.request("DELETE", "#{@base}/#{Shoal.seg(name)}")
    end
  end

  # One agent's computer. Get it with Client#computer.
  class Computer
    FIELDS = %w[id agent_id status last_active_at blueprint image_version upgrade_available size labels internet
                stop_when_idle mail_allow storage_bytes metadata mcp_url mcp_key rap_url callback_url addresses
                created_at last_run_at].freeze
    attr_reader(*FIELDS)

    def initialize(transport, data)
      @t = transport
      load(data)
    end

    # This computer's secrets. Organization-wide ones show up in list too.
    def secrets
      Secrets.new(@t, "#{path}/secrets")
    end

    # This computer's events as they happen: see Client#stream.
    def stream(types: nil, after: nil, on_connect: nil, &block)
      s = Stream.new(@t, agent_id: agent_id, types: types, after: after, on_connect: on_connect)
      block ? s.each(&block) : s
    end

    # The agent Shoal runs on this computer: its settings, MCP servers, skills and runs.
    def agent
      Agent.new(@t, path)
    end

    def refresh
      load(@t.request("GET", path))
    end

    # Change settings. The size can only change while the computer is stopped.
    def update(size: nil, internet: nil, stop_when_idle: nil, metadata: nil)
      body = Shoal.compact(size: size, internet: internet, stop_when_idle: stop_when_idle, metadata: metadata)
      load(@t.request("PATCH", path, body: body, retry_safe: true))
    end

    # Move a stopped computer to its blueprint's newest image. Files and data stay.
    def upgrade
      load(@t.request("POST", "#{path}/upgrade"))
    end

    # Delete the computer and everything on it. The agent id can be used again afterwards.
    def delete
      @t.request("DELETE", path)
    end

    # The computer's MCP server, to hand its tools to your agent: { url:, headers: }.
    def mcp
      raise NotAvailableError.new("This computer isn't serving tools yet. Try again in a moment.", status: 503, code: "not_available") if mcp_url.nil? || mcp_url.empty?

      # The computer's own key opens this computer only; give an agent that, not your API key.
      { url: mcp_url, headers: { "Authorization" => "Bearer #{mcp_key || @t.api_key}" }, transport: "streamable_http" }
    end

    def to_h
      FIELDS.to_h { |f| [f, instance_variable_get("@#{f}")] }
    end

    private

    def path
      "/computers/#{Shoal.seg(@agent_id)}"
    end

    def load(d)
      FIELDS.each { |f| instance_variable_set("@#{f}", d[f]) }
      self
    end
  end

  # The images new computers start from.
  class Blueprints
    def initialize(transport)
      @t = transport
    end

    def list
      @t.request("GET", "/blueprints")["data"]
    end

    def get(slug)
      @t.request("GET", "/blueprints/#{Shoal.seg(slug)}")
    end

    # Create or update a blueprint. A changed init script queues a new image build.
    def put(slug, init_script: nil, description: nil, tools: nil, size: nil, internet: nil, stop_when_idle: nil,
            secret_names: nil, note: nil)
      body = Shoal.compact(init_script: init_script, description: description, tools: tools, size: size,
                           internet: internet, stop_when_idle: stop_when_idle, secret_names: secret_names, note: note)
      @t.request("PUT", "/blueprints/#{Shoal.seg(slug)}", body: body)
    end
  end
end
