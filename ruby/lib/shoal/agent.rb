module Shoal
  # One run of the computer's agent. Get one with Agent#run.
  class Run
    FIELDS = %w[id state answer error origin continued_from created_at updated_at usage approvals helpers].freeze
    FINISHED = %w[waiting done failed cancelled].freeze
    attr_reader(*FIELDS)

    def initialize(agent, data)
      @agent = agent
      load(data)
    end

    # true once the run has stopped. "waiting" means it answered and can be continued.
    def finished?
      FINISHED.include?(state)
    end

    def refresh
      load(t.request("GET", path))
    end

    # Wait until the run stops, or stops for an approval (state "approval"). Read #answer.
    # Raises RunFailedError if it failed or was cancelled, RunTimeoutError after timeout seconds.
    def wait(timeout: 600, poll: 2, raise_on_failure: true)
      deadline = timeout && (Process.clock_gettime(Process::CLOCK_MONOTONIC) + timeout)
      until finished? || state == "approval"
        raise RunTimeoutError, self if deadline && Process.clock_gettime(Process::CLOCK_MONOTONIC) >= deadline

        sleep(poll)
        refresh
      end
      raise RunFailedError, self if raise_on_failure && %w[failed cancelled].include?(state)

      self
    end

    # Yields each step, oldest first: input, assistant text, tool calls and results, approvals, state changes.
    # With follow: true (default), keeps waiting for new steps until the run stops.
    def events(after: 0, follow: true)
      return enum_for(:events, after: after, follow: follow) unless block_given?

      cursor = after
      loop do
        page = t.request("GET", "#{path}/events", query: { after: cursor, wait: follow ? 20 : 0 })
        (page["events"] || []).each { |e| yield e }
        cursor = page["next"] || cursor
        break unless follow
        next unless (page["events"] || []).empty?

        refresh
        break if finished?
      end
    end

    # Send the running agent a message; it reads it at its next step.
    def message(text)
      load(t.request("POST", "#{path}/messages", body: { input: text }))
    end

    def cancel
      load(t.request("POST", "#{path}/cancel"))
    end

    # Approve a waiting step: by id, or the only one waiting.
    def approve(approval = nil, reason: nil)
      decide("approve", approval, reason)
    end

    def deny(approval = nil, reason: nil)
      decide("deny", approval, reason)
    end

    # Start a new run that carries on from this one's conversation.
    def follow_up(text)
      @agent.run(text, continue_from: id)
    end

    def to_h
      FIELDS.to_h { |f| [f, instance_variable_get("@#{f}")] }
    end

    private

    def t
      @agent.transport
    end

    def path
      "#{@agent.runs_path}/#{Shoal.seg(id)}"
    end

    def decide(decision, approval, reason)
      if approval.nil?
        raise Error, "Run #{id} has #{approvals.length} approvals waiting; pass the id of one." unless approvals.length == 1

        approval = approvals.first["id"]
      end
      load(t.request("POST", "#{path}/approvals/#{Shoal.seg(approval)}", body: Shoal.compact(decision: decision, reason: reason)))
    end

    def load(d)
      FIELDS.each { |f| instance_variable_set("@#{f}", d[f]) if d.key?(f) }
      @approvals ||= []
      @helpers ||= []
      @usage ||= {}
      self
    end
  end

  # The agent Shoal runs on a computer, with your organization's model key.
  #
  #   pc.agent.configure(provider: "openai", model: "gpt-5", wake_on: ["mail"])
  #   puts pc.agent.ask("Summarise today's mail")
  class Agent
    attr_reader :transport, :path, :runs_path

    def initialize(transport, computer_path)
      @transport = transport
      @path = "#{computer_path}/agent"
      @runs_path = "#{computer_path}/runs"
    end

    # { "enabled", "settings" (nil while off), "mcp_servers" }
    def get
      @transport.request("GET", path)
    end

    # Replace every setting and turn the agent on. Other settings: instructions, effort, limits, wake_on, schedules,
    # ask_before, approval_timeout_secs, helpers, skills.
    def configure(provider:, model:, **settings)
      @transport.request("PUT", path, body: { provider: provider, model: model, **settings })
    end

    # Change only the settings given; the rest stay. Turns the agent on.
    def update(**settings)
      @transport.request("PATCH", path, body: settings, retry_safe: true)
    end

    # Turn the agent off. Its runs stay readable.
    def turn_off
      @transport.request("DELETE", path)
    end

    # Remote MCP servers the agent and its scripts can call, each with its last check.
    def mcp_servers
      @transport.request("GET", "#{path}/mcp")["servers"]
    end

    # Replace them: [{ name:, url:, headers: {...}, tools: [...] }]. Header values may use {{secret:NAME}}.
    def set_mcp_servers(servers)
      @transport.request("PUT", "#{path}/mcp", body: { servers: servers })["servers"]
    end

    def skills
      @transport.request("GET", "#{path}/skills")["skills"]
    end

    # Replace them: [{ name:, description:, content:, enabled:, always: }]. The agent must be on.
    def set_skills(skills)
      @transport.request("PUT", "#{path}/skills", body: { skills: skills })["skills"]
    end

    # Start a run and return at once. Use run.wait for the answer.
    def run(input, continue_from: nil)
      Run.new(self, @transport.request("POST", runs_path, body: Shoal.compact(input: input, continue_from: continue_from)))
    end

    # Start a run, wait for it and return the answer. Raises if it fails, times out or waits for an approval.
    def ask(input, timeout: 600)
      r = run(input).wait(timeout: timeout)
      raise Error.new("Run #{r.id} is waiting for an approval", code: "approval") if r.state == "approval"

      r.answer || ""
    end

    # The latest runs, newest first.
    def runs(limit: 20)
      @transport.request("GET", runs_path, query: { limit: limit })["runs"].map { |d| Run.new(self, d) }
    end

    def get_run(id)
      Run.new(self, @transport.request("GET", "#{runs_path}/#{Shoal.seg(id)}"))
    end
  end
end
