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
    def request(method, path, body: nil, query: nil, retry_safe: nil, bytes: nil, raw: false)
      retry_safe = %w[GET PUT DELETE].include?(method) if retry_safe.nil?
      attempts = retry_safe ? @max_retries + 1 : 1
      uri = URI("#{@base}#{path}")
      q = (query || {}).reject { |_, v| v.nil? || v == "" }
      uri.query = URI.encode_www_form(q) unless q.empty?
      attempt = 0
      loop do
        begin
          res = send_once(method, uri, body, bytes)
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

    private

    def send_once(method, uri, body, bytes = nil)
      http = Net::HTTP.new(uri.host, uri.port)
      http.use_ssl = uri.scheme == "https"
      http.open_timeout = @timeout
      http.read_timeout = @timeout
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
