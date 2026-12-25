module Shoal
  # The events meant for a person, as an app shows them. A stream link for an app carries only these.
  APP_EVENTS = %w[agent.said agent.question agent.needs_approval agent.answered agent.failed agent.sent].freeze

  # One piece of a live run (Run#stream). type "text": a piece of the reply as the model writes it (thread, text).
  # type "step": a whole step, as #events gives it (step). The main agent's thread is "main"; a helper's is its id.
  StreamEvent = Struct.new(:type, :thread, :text, :step, keyword_init: true)

  # One run of the computer's agent. Get one with Agent#run.
  class Run
    FIELDS = %w[id state answer error origin continued_from created_at updated_at usage approvals questions helpers].freeze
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

    # Wait until the run stops, or stops for a person: an approval (state "approval") or a question (state
    # "question"). Read #answer, or #approvals and #questions when it waits on someone.
    # Raises RunFailedError if it failed or was cancelled, RunTimeoutError after timeout seconds.
    def wait(timeout: 600, poll: 2, raise_on_failure: true)
      deadline = timeout && (Process.clock_gettime(Process::CLOCK_MONOTONIC) + timeout)
      until finished? || %w[approval question].include?(state)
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

    # The run live: yields each step as it happens and, between them, the reply as the model writes it (type
    # "text"). Text pieces aren't stored: the whole reply still arrives as an "assistant" step. Returns when the run
    # stops or waits for a person (an approval or a question), with the run refreshed.
    def stream(after: 0)
      return enum_for(:stream, after: after) unless block_given?

      cursor = after
      loop do
        waits = false
        t.sse("#{path}/events", after: cursor) do |event, data|
          case event
          when "delta"
            d = JSON.parse(data)
            yield StreamEvent.new(type: "text", thread: d["thread"] || "main", text: d["text"].to_s)
            nil
          when "event"
            step = JSON.parse(data)
            cursor = step["seq"] || cursor
            yield StreamEvent.new(type: "step", thread: step["thread"] || "main", text: "", step: step)
            # A step that waits for a person: the run waits too, and the stream would idle until they answer.
            if %w[approval question].include?(step["kind"]) && !step["decision"] && !step["answer"]
              waits = true
              :stop
            end
          when "end"
            cursor = JSON.parse(data.empty? ? "{}" : data)["next"] || cursor
            nil
          end
        end
        refresh
        break if finished? || %w[approval question].include?(state)

        sleep(0.5) unless waits
      end
      self
    end

    # This run as a conversation, oldest first: what a person should see. Each message is a hash with id, run, seq,
    # at, from ("person", "agent" or "shoal"), type ("message", "question", "approval" or "status") and text; a
    # question or approval also says how it ended. Notes to the agent, its helpers and its tool calls are left out.
    def messages
      t.request("GET", "#{path}/messages")["messages"]
    end

    # This run and the runs it carries on from (continued_from), oldest first, as one conversation:
    # { "runs" => [...], "messages" => [...], "more" => bool }. more is true when earlier runs were left out.
    def conversation
      t.request("GET", "#{path}/conversation")
    end

    # Send the running agent a message; it reads it at its next step.
    # Send the running agent a message, with files on the computer if you like.
    def message(text = "", files: nil)
      load(t.request("POST", "#{path}/messages", body: Shoal.compact(input: text, files: files && !files.empty? ? files : nil)))
    end

    def cancel
      load(t.request("POST", "#{path}/cancel"))
    end

    # Approve a waiting step: by id, or the only one waiting.
    # Answers a question the agent asked (agent.question): by its id, or the only one waiting when it is nil.
    # When it gave choices, the answer must be one of them. The run carries on from where it waited.
    def reply(question, answer)
      if question.nil?
        raise Error, "Run #{id} has #{questions.length} questions waiting; pass the id of one." unless questions.length == 1

        question = questions.first["id"]
      end
      load(t.request("POST", "#{path}/questions/#{Shoal.seg(question)}", body: { answer: answer }))
    end

    def approve(approval = nil, reason: nil)
      decide("approve", approval, reason)
    end

    def deny(approval = nil, reason: nil)
      decide("deny", approval, reason)
    end

    # Start a new run that carries on from this one's conversation.
    def follow_up(text = "", files: nil)
      @agent.run(text, continue_from: id, files: files)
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
      @questions ||= []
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

    # The computer's remote MCP servers. Deprecated: use Computer#mcp_servers, the same list.
    def mcp_servers
      @transport.request("GET", "#{path}/mcp")["servers"]
    end

    # Deprecated: use Computer#set_mcp_servers, the same list.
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

    # Start a run and return at once. Use run.wait for the answer. files: up to 10 paths on the computer (upload them
    # with pc.files first); images go to models that can see them.
    def run(input = "", continue_from: nil, files: nil)
      body = Shoal.compact(input: input, continue_from: continue_from, files: files && !files.empty? ? files : nil)
      Run.new(self, @transport.request("POST", runs_path, body: body))
    end

    # Start a run, wait for it and return the answer. Raises if it fails, times out or waits for an approval.
    def ask(input, timeout: 600)
      r = run(input).wait(timeout: timeout)
      raise Error.new("Run #{r.id} is waiting for an approval", code: "approval") if r.state == "approval"
      raise Error.new("Run #{r.id} asked a question and waits for the answer", code: "question") if r.state == "question"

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
