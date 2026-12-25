module Shoal
  # Sends requests, retrying the ones that are safe to repeat.
  class Transport
    attr_reader :api_key

    RETRY_STATUS = [429, 500, 502, 504].freeze

    def initialize(api_key:, base_url:, timeout:, max_retries:)
      @api_key = api_key
      @base = URI(base_url.sub(%r{/+\z}, ""))
      @timeout = timeout
      @max_retries = max_retries
    end

    # bytes: a String sent as the body in place of JSON. raw: answer with the body as it is, not parsed.
    # timeout: replaces the client's for this request (a browser action may wait on the page).
    def request(method, path, body: nil, query: nil, retry_safe: nil, bytes: nil, raw: false, timeout: nil)
      retry_safe = %w[GET PUT DELETE].include?(method) if retry_safe.nil?
      attempts = retry_safe ? @max_retries + 1 : 1
      uri = URI("#{@base}#{path}")
      q = (query || {}).reject { |_, v| v.nil? || v == "" }
      uri.query = URI.encode_www_form(q) unless q.empty?
      attempt = 0
      loop do
        begin
          res = timeout ? send_once(method, uri, body, bytes, timeout) : send_once(method, uri, body, bytes)
        rescue Timeout::Error, SystemCallError, IOError, OpenSSL::SSL::SSLError, SocketError => e
          attempt += 1
          if attempt < attempts
            sleep(backoff(attempt - 1))
            next
          end
          raise ConnectionError.new("Couldn't reach Shoal: #{e.message}")
        end
        status = res.code.to_i
        if RETRY_STATUS.include?(status) && attempt + 1 < attempts
          attempt += 1
          sleep(backoff(attempt - 1))
          next
        end
        return nil if status == 204
        return res.body.to_s.b if raw && status < 400

        parsed = begin
          res.body.nil? || res.body.empty? ? nil : JSON.parse(res.body)
        rescue JSON::ParserError
          res.body
        end
        raise Shoal.error_for(status, parsed) if status >= 400
        return parsed
      end
    end

    # A server-sent event stream: yields (event, data) for each frame, comments skipped. Return :stop from the
    # block to close it early.
    def sse(path, after: 0)
      uri = URI("#{@base}#{path}")
      uri.query = URI.encode_www_form(after: after)
      http = Net::HTTP.new(uri.host, uri.port)
      http.use_ssl = uri.scheme == "https"
      http.open_timeout = @timeout
      http.read_timeout = nil # a stream lasts as long as the run; the server sends a comment every 15 s
      req = Net::HTTP::Get.new(uri.request_uri)
      req["Authorization"] = "Bearer #{@api_key}"
      req["User-Agent"] = "shoal-ruby/#{VERSION}"
      req["Accept"] = "text/event-stream"
      req["Last-Event-ID"] = after.to_s
      catch(:sse_stop) do
        http.request(req) do |res|
          status = res.code.to_i
          if status >= 400
            body = res.read_body.to_s
            parsed = begin
              JSON.parse(body)
            rescue JSON::ParserError
              body
            end
            raise Shoal.error_for(status, parsed)
          end
          buf = +""
          res.read_body do |chunk|
            buf << chunk.gsub(/\r\n?/, "\n")
            while (at = buf.index("\n\n"))
              frame = buf.slice!(0, at + 2)
              event, data = Transport.frame(frame)
              throw :sse_stop if event && yield(event, data) == :stop
            end
          end
          event, data = Transport.frame(buf)
          yield(event, data) if event
        end
      end
    rescue Timeout::Error, SystemCallError, IOError, OpenSSL::SSL::SSLError, SocketError => e
      raise ConnectionError.new("Couldn't reach Shoal: #{e.message}")
    end

    # One frame's event and data, or nil for a frame of comments only.
    def self.frame(raw)
      event = "message"
      data = []
      raw.split("\n").each do |line|
        next if line.empty? || line.start_with?(":")

        name, value = line.split(":", 2)
        value = value.to_s.sub(/\A /, "")
        case name
        when "event" then event = value
        when "data" then data << value
        end
      end
      return nil if data.empty? && event == "message"

      [event, data.join("\n")]
    end

    private

    def send_once(method, uri, body, bytes = nil, timeout = nil)
      http = Net::HTTP.new(uri.host, uri.port)
      http.use_ssl = uri.scheme == "https"
      http.open_timeout = @timeout
      http.read_timeout = timeout || @timeout
      req = Net::HTTPGenericRequest.new(method, !body.nil? || !bytes.nil?, true, uri.request_uri)
      req["Authorization"] = "Bearer #{@api_key}"
      req["User-Agent"] = "shoal-ruby/#{VERSION}"
      if !bytes.nil?
        req["Content-Type"] = "application/octet-stream"
        req.body = bytes.b
      elsif !body.nil?
        req["Content-Type"] = "application/json"
        req.body = JSON.generate(body)
      end
      http.request(req)
    end

    def backoff(attempt)
      [8.0, 0.5 * (2**attempt)].min * (0.5 + rand / 2)
    end
  end

  def self.seg(s)
    URI.encode_www_form_component(s.to_s).gsub("+", "%20")
  end

  def self.compact(h)
    h.reject { |_, v| v.nil? }
  end
end
