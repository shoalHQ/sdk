require "socket"
require "securerandom"
require "digest/sha1"

module Shoal
  # A small WebSocket client (RFC 6455), enough for live events: text messages, ping, pong and close.
  # Standard library only.
  class WebSocketClient
    GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11".freeze
    MAX_MESSAGE = 4 << 20

    def initialize(url, timeout: 15)
      uri = URI(url)
      secure = uri.scheme == "wss"
      raise ConnectionError, "not a WebSocket link" unless secure || uri.scheme == "ws"

      port = uri.port || (secure ? 443 : 80)
      sock = open_tcp(uri.host, port, secure, timeout)
      if secure
        ctx = OpenSSL::SSL::SSLContext.new
        ctx.set_params(verify_mode: OpenSSL::SSL::VERIFY_PEER)
        ssl = OpenSSL::SSL::SSLSocket.new(sock, ctx)
        ssl.hostname = uri.host
        ssl.sync_close = true
        ssl.connect
        sock = ssl
      end
      @sock = sock
      @lock = Mutex.new
      handshake(uri, timeout)
    end

    def send_text(s)
      write_frame(0x1, s.b)
    end

    # The next whole text message, answering pings; nil once the server closes. Raises on silence past idle.
    def read_text(idle)
      msg = +""
      loop do
        b0, b1 = read_exactly(2, idle).bytes
        fin = b0 & 0x80 != 0
        op = b0 & 0x0f
        n = b1 & 0x7f
        n = read_exactly(2, idle).unpack1("n") if n == 126
        n = read_exactly(8, idle).unpack1("Q>") if n == 127
        raise ConnectionError, "message too large" if n > MAX_MESSAGE || msg.bytesize + n > MAX_MESSAGE

        mask = b1 & 0x80 != 0 ? read_exactly(4, idle).bytes : nil
        payload = n.zero? ? +"" : read_exactly(n, idle)
        payload = payload.bytes.each_with_index.map { |c, i| c ^ mask[i % 4] }.pack("C*") if mask
        case op
        when 0x8
          write_frame(0x8, payload.byteslice(0, 2) || "") rescue nil
          return nil
        when 0x9 then write_frame(0xA, payload)
        when 0xA then next
        when 0x0, 0x1, 0x2
          msg << payload
          return msg.force_encoding("UTF-8") if fin
        end
      end
    end

    def close
      write_frame(0x8, [1000].pack("n")) rescue nil
      @sock.close rescue nil
    end

    private

    def open_tcp(host, port, secure, timeout)
      proxy = ENV[secure ? "https_proxy" : "http_proxy"] || ENV[secure ? "HTTPS_PROXY" : "HTTP_PROXY"]
      no_proxy = (ENV["no_proxy"] || ENV["NO_PROXY"] || "").split(",").map(&:strip)
      if proxy && !proxy.empty? && no_proxy.none? { |h| !h.empty? && (host == h || host.end_with?(h.sub(/^\*?\.?/, "."))) }
        pu = URI(proxy)
        sock = Socket.tcp(pu.host, pu.port, connect_timeout: timeout)
        sock.write("CONNECT #{host}:#{port} HTTP/1.1\r\nHost: #{host}:#{port}\r\n\r\n")
        status = sock.gets.to_s
        nil while (line = sock.gets) && line != "\r\n"
        raise ConnectionError, "proxy refused the tunnel to #{host}" unless status =~ %r{\AHTTP/1\.[01] 200}

        sock
      else
        Socket.tcp(host, port, connect_timeout: timeout)
      end
    end

    def handshake(uri, timeout)
      key = [SecureRandom.random_bytes(16)].pack("m0")
      host = uri.port && ![80, 443].include?(uri.port) ? "#{uri.host}:#{uri.port}" : uri.host
      @sock.write("GET #{uri.request_uri} HTTP/1.1\r\nHost: #{host}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" \
                  "Sec-WebSocket-Key: #{key}\r\nSec-WebSocket-Version: 13\r\nUser-Agent: shoal-ruby/#{VERSION}\r\n\r\n")
      status = read_line(timeout)
      headers = {}
      while (line = read_line(timeout)) != ""
        k, v = line.split(":", 2)
        headers[k.strip.downcase] = v.to_s.strip
      end
      unless status =~ %r{\AHTTP/1\.1 101}
        raise ConnectionError, "the server answered #{status}"
      end

      want = [Digest::SHA1.digest(key + GUID)].pack("m0")
      raise ConnectionError, "the server's WebSocket handshake didn't check out" unless headers["sec-websocket-accept"] == want
    end

    def read_line(timeout)
      line = +""
      loop do
        c = read_exactly(1, timeout)
        break if c == "\n"

        line << c
      end
      line.chomp("\r")
    end

    def read_exactly(n, timeout)
      buf = +"".b
      while buf.bytesize < n
        chunk = @sock.read_nonblock(n - buf.bytesize, exception: false)
        case chunk
        when :wait_readable
          raise ConnectionError, "no message for #{timeout}s" unless IO.select([@sock], nil, nil, timeout)
        when :wait_writable
          IO.select(nil, [@sock], nil, timeout)
        when nil
          raise ConnectionError, "the connection closed"
        else
          buf << chunk
        end
      end
      buf
    rescue OpenSSL::SSL::SSLError, IOError, SystemCallError => e
      # IOError includes a socket closed by #close from another thread while this one waits on it.
      raise ConnectionError, e.message
    end

    def write_frame(op, payload)
      payload = payload.b
      n = payload.bytesize
      head = [0x80 | op].pack("C")
      head << if n < 126 then [0x80 | n].pack("C")
              elsif n < 65_536 then [0x80 | 126, n].pack("Cn")
              else [0x80 | 127, n].pack("CQ>")
              end
      mask = SecureRandom.random_bytes(4).bytes
      masked = payload.bytes.each_with_index.map { |c, i| c ^ mask[i % 4] }.pack("C*")
      @lock.synchronize { @sock.write(head + mask.pack("C*") + masked) }
    end
  end
end
