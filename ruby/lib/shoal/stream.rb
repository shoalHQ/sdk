module Shoal
  # The organization's events as they happen, over one WebSocket the SDK keeps open. A dropped connection is made
  # again and picks up after the last event received, so nothing is missed and nothing comes twice.
  #
  #   shoal.stream(types: ["mail.received", "agent.*"]) do |event|
  #     puts event["type"], event["data"]
  #   end
  #
  # Each event is {"id", "type", "agent_id", "created_at", "data"}, as Client#events gives them. The block runs
  # until #close is called (from inside it, or another thread) or an error that trying again won't fix.
  class Stream
    PING_EVERY = 30 # the server answers the text "ping" with "pong"
    IDLE_LIMIT = 75 # no message for this long: the connection is gone, make a new one
    SEEN_MAX = 1000 # a reconnect replays from the last event, so a few can come twice

    attr_reader :last_event_id

    def initialize(transport, agent_id: nil, types: nil, after: nil, on_connect: nil)
      @t = transport
      @agent_id = agent_id
      @types = types
      @last_event_id = after
      @on_connect = on_connect
      @seen = {}
      @closed = false
      @backoff = 0.5
      @lock = Mutex.new
    end

    # Yields each event; returns once closed. Without a block, an Enumerator.
    def each
      return enum_for(:each) unless block_given?

      until @closed
        ws = connect
        next unless ws

        pinger = Thread.new do
          loop do
            sleep PING_EVERY
            ws.send_text("ping")
          end
        rescue StandardError
          nil
        end
        begin
          while (text = ws.read_text(IDLE_LIMIT))
            next if text == "pong"

            m = JSON.parse(text) rescue next
            case m["op"]
            when "hello"
              @backoff = 0.5
              @on_connect&.call
            when "event"
              e = m["event"] || {}
              id = e["id"]
              next if id.nil? || @seen.key?(id)

              @seen[id] = true
              @seen.shift if @seen.size > SEEN_MAX
              @last_event_id = id
              yield e
              break if @closed
            end
          end
        rescue ConnectionError
          nil # dropped, or silent too long: connect again
        ensure
          pinger.kill
          ws.close
          @lock.synchronize { @ws = nil }
        end
        pause unless @closed
      end
    end

    # Changes what the stream receives, now and after any reconnect.
    def set_filter(agent_id: nil, types: nil)
      @agent_id = agent_id
      @types = types
      ws = @lock.synchronize { @ws }
      ws&.send_text(JSON.generate(op: "filter", agent_id: agent_id, types: types))
    rescue StandardError
      nil # the reconnect sends it
    end

    def close
      @closed = true
      ws = @lock.synchronize { @ws }
      ws&.close
    end

    private

    def connect
      body = Shoal.compact(agent_id: @agent_id, types: @types, after: @last_event_id)
      link = @t.request("POST", "/stream", body: body, retry_safe: true)
      ws = WebSocketClient.new(link["url"])
      @lock.synchronize { @ws = ws }
      ws
    rescue AuthenticationError, InvalidRequestError, NotFoundError
      raise # a bad key or filter doesn't get better by trying again
    rescue Error, SystemCallError, SocketError, OpenSSL::SSL::SSLError, IOError
      pause
      nil
    end

    def pause
      sleep(@backoff * (0.5 + rand / 2))
      @backoff = [@backoff * 2, 30].min
    end
  end
end
