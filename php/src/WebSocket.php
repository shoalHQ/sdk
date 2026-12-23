<?php

declare(strict_types=1);

namespace Shoal;

/** A small WebSocket client (RFC 6455), enough for live events: text messages, ping, pong and close. */
class WebSocketClient
{
    private const GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';
    private const MAX_MESSAGE = 4 << 20;

    /** @var resource */
    private $sock;
    private string $buf = '';

    public function __construct(string $url, float $timeout = 15)
    {
        $u = parse_url($url);
        $scheme = $u['scheme'] ?? '';
        if ($scheme !== 'ws' && $scheme !== 'wss') {
            throw new ConnectionError('not a WebSocket link');
        }
        $secure = $scheme === 'wss';
        $host = $u['host'] ?? '';
        $port = $u['port'] ?? ($secure ? 443 : 80);
        $this->sock = $this->open($host, $port, $secure, $timeout);
        $key = base64_encode(random_bytes(16));
        $path = ($u['path'] ?? '/') . (isset($u['query']) ? '?' . $u['query'] : '');
        $hostHeader = isset($u['port']) ? "$host:$port" : $host;
        $this->write("GET $path HTTP/1.1\r\nHost: $hostHeader\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            . "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nUser-Agent: shoal-php/" . Shoal::VERSION . "\r\n\r\n");
        $head = '';
        $deadline = microtime(true) + $timeout;
        while (!str_contains($head, "\r\n\r\n")) {
            $head .= $this->readSome($deadline);
        }
        [$head, $this->buf] = explode("\r\n\r\n", $head, 2);
        $lines = explode("\r\n", $head);
        if (!preg_match('#^HTTP/1\.1 101#', $lines[0])) {
            throw new ConnectionError("the server answered {$lines[0]}");
        }
        $accept = '';
        foreach ($lines as $l) {
            if (stripos($l, 'sec-websocket-accept:') === 0) {
                $accept = trim(substr($l, 21));
            }
        }
        if ($accept !== base64_encode(sha1($key . self::GUID, true))) {
            throw new ConnectionError("the server's WebSocket handshake didn't check out");
        }
    }

    public function sendText(string $s): void
    {
        $this->frame(0x1, $s);
    }

    /**
     * The next whole text message, answering pings; null once the server closes; false when nothing came before
     * $wait seconds passed (the connection may still be fine).
     */
    public function readText(float $wait): string|null|false
    {
        $deadline = microtime(true) + $wait;
        $msg = '';
        while (true) {
            $h = $this->need(2, $deadline);
            if ($h === false) {
                if ($msg === '') {
                    return false;
                }
                $deadline = microtime(true) + 30; // the rest of a message is on its way
                continue;
            }
            $fin = (ord($h[0]) & 0x80) !== 0;
            $op = ord($h[0]) & 0x0f;
            $n = ord($h[1]) & 0x7f;
            $long = $deadline + 30;
            if ($n === 126) {
                $n = unpack('n', $this->mustNeed(2, $long))[1];
            } elseif ($n === 127) {
                $n = unpack('J', $this->mustNeed(8, $long))[1];
            }
            if ($n > self::MAX_MESSAGE || strlen($msg) + $n > self::MAX_MESSAGE) {
                throw new ConnectionError('message too large');
            }
            $mask = (ord($h[1]) & 0x80) ? $this->mustNeed(4, $long) : null;
            $payload = $n ? $this->mustNeed($n, $long) : '';
            if ($mask !== null) {
                $payload ^= str_repeat($mask, intdiv($n, 4) + 1) & str_repeat("\xff", $n);
                $payload = substr($payload, 0, $n);
            }
            if ($op === 0x8) {
                try {
                    $this->frame(0x8, substr($payload, 0, 2));
                } catch (\Throwable) {
                }
                return null;
            }
            if ($op === 0x9) {
                $this->frame(0xA, $payload);
                continue;
            }
            if ($op === 0xA) {
                continue;
            }
            $msg .= $payload;
            if ($fin) {
                return $msg;
            }
        }
    }

    public function close(): void
    {
        try {
            $this->frame(0x8, pack('n', 1000));
        } catch (\Throwable) {
        }
        @fclose($this->sock);
    }

    /** @return resource */
    private function open(string $host, int $port, bool $secure, float $timeout)
    {
        $proxy = getenv($secure ? 'https_proxy' : 'http_proxy') ?: getenv($secure ? 'HTTPS_PROXY' : 'HTTP_PROXY');
        $noProxy = array_filter(array_map('trim', explode(',', (string) (getenv('no_proxy') ?: getenv('NO_PROXY')))));
        foreach ($noProxy as $h) {
            $h = ltrim($h, '*.');
            if ($host === $h || str_ends_with($host, ".$h")) {
                $proxy = '';
            }
        }
        $ctx = stream_context_create(['ssl' => ['peer_name' => $host, 'SNI_enabled' => true, 'verify_peer' => true]]);
        if ($proxy) {
            $p = parse_url($proxy);
            $sock = @stream_socket_client("tcp://{$p['host']}:" . ($p['port'] ?? 80), $errno, $err, $timeout, STREAM_CLIENT_CONNECT, $ctx);
            if (!$sock) {
                throw new ConnectionError("Couldn't reach the proxy: $err");
            }
            fwrite($sock, "CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\n\r\n");
            $status = (string) fgets($sock);
            while (($line = fgets($sock)) !== false && $line !== "\r\n") {
            }
            if (!preg_match('#^HTTP/1\.[01] 200#', $status)) {
                throw new ConnectionError("proxy refused the tunnel to $host");
            }
            if ($secure && !stream_socket_enable_crypto($sock, true, STREAM_CRYPTO_METHOD_TLS_CLIENT)) {
                throw new ConnectionError("TLS to $host failed");
            }
        } else {
            $target = ($secure ? 'tls' : 'tcp') . "://$host:$port";
            $sock = @stream_socket_client($target, $errno, $err, $timeout, STREAM_CLIENT_CONNECT, $ctx);
            if (!$sock) {
                throw new ConnectionError("Couldn't reach $host: $err");
            }
        }
        stream_set_blocking($sock, false);
        return $sock;
    }

    private function readSome(float $deadline): string
    {
        while (true) {
            $chunk = fread($this->sock, 65536);
            if ($chunk !== false && $chunk !== '') {
                return $chunk;
            }
            if (feof($this->sock)) {
                throw new ConnectionError('the connection closed');
            }
            $left = $deadline - microtime(true);
            if ($left <= 0) {
                return '';
            }
            $r = [$this->sock];
            $w = $e = null;
            @stream_select($r, $w, $e, (int) $left, (int) (fmod($left, 1) * 1e6));
        }
    }

    private function need(int $n, float $deadline): string|false
    {
        while (strlen($this->buf) < $n) {
            $chunk = $this->readSome($deadline);
            if ($chunk === '') {
                return false;
            }
            $this->buf .= $chunk;
        }
        $out = substr($this->buf, 0, $n);
        $this->buf = substr($this->buf, $n);
        return $out;
    }

    private function mustNeed(int $n, float $deadline): string
    {
        $out = $this->need($n, $deadline);
        if ($out === false) {
            throw new ConnectionError('the connection stalled');
        }
        return $out;
    }

    private function frame(int $op, string $payload): void
    {
        $n = strlen($payload);
        $head = chr(0x80 | $op) . match (true) {
            $n < 126 => chr(0x80 | $n),
            $n < 65536 => chr(0x80 | 126) . pack('n', $n),
            default => chr(0x80 | 127) . pack('J', $n),
        };
        $mask = random_bytes(4);
        $masked = $n ? $payload ^ substr(str_repeat($mask, intdiv($n, 4) + 1), 0, $n) : '';
        $this->write($head . $mask . $masked);
    }

    private function write(string $data): void
    {
        $deadline = microtime(true) + 15;
        while ($data !== '') {
            $wrote = @fwrite($this->sock, $data);
            if ($wrote === false) {
                throw new ConnectionError('the connection closed');
            }
            $data = substr($data, $wrote);
            if ($data !== '') {
                if (microtime(true) > $deadline) {
                    throw new ConnectionError('the connection stalled');
                }
                $r = null;
                $w = [$this->sock];
                $e = null;
                @stream_select($r, $w, $e, 1);
            }
        }
    }
}

/**
 * The organization's events as they happen, over one WebSocket the SDK keeps open. A dropped connection is made
 * again and picks up after the last event received, so nothing is missed and nothing comes twice.
 *
 *     foreach ($shoal->stream(types: ['mail.received', 'agent.*']) as $event) {
 *         echo $event['type'], ' ', json_encode($event['data']), "\n";
 *     }
 *
 * Each event is ['id', 'type', 'agent_id', 'created_at', 'data'], as Shoal::events() gives them.
 * @implements \IteratorAggregate<int, array>
 */
class EventStream implements \IteratorAggregate
{
    private const PING_EVERY = 30.0; // the server answers the text "ping" with "pong"
    private const IDLE_LIMIT = 75.0; // no message for this long: the connection is gone, make a new one
    private const SEEN_MAX = 1000; // a reconnect replays from the last event, so a few can come twice

    public ?string $lastEventId;
    private ?WebSocketClient $ws = null;
    private array $seen = [];
    private bool $closed = false;
    private float $backoff = 0.5;

    public function __construct(
        private readonly Transport $t,
        private ?string $agentId = null,
        private ?array $types = null,
        ?string $after = null,
        private readonly ?\Closure $onConnect = null,
    ) {
        $this->lastEventId = $after;
    }

    public function getIterator(): \Generator
    {
        while (!$this->closed) {
            if ($this->ws === null) {
                $this->connect();
                continue;
            }
            $lastMessage = microtime(true);
            try {
                while (!$this->closed) {
                    $text = $this->ws->readText(self::PING_EVERY);
                    if ($text === false) {
                        if (microtime(true) - $lastMessage > self::IDLE_LIMIT) {
                            break; // silent too long: connect again
                        }
                        $this->ws->sendText('ping');
                        continue;
                    }
                    if ($text === null) {
                        break; // the server closed: connect again
                    }
                    $lastMessage = microtime(true);
                    if ($text === 'pong') {
                        continue;
                    }
                    $m = json_decode($text, true);
                    if (!is_array($m)) {
                        continue;
                    }
                    if (($m['op'] ?? '') === 'hello') {
                        $this->backoff = 0.5;
                        if ($this->onConnect) {
                            ($this->onConnect)();
                        }
                    } elseif (($m['op'] ?? '') === 'event') {
                        $id = $m['event']['id'] ?? null;
                        if (!$id || isset($this->seen[$id])) {
                            continue;
                        }
                        $this->seen[$id] = true;
                        if (count($this->seen) > self::SEEN_MAX) {
                            unset($this->seen[array_key_first($this->seen)]);
                        }
                        $this->lastEventId = $id;
                        yield $m['event'];
                    }
                }
            } catch (ConnectionError) {
                // dropped: connect again
            }
            $this->drop();
            if (!$this->closed) {
                $this->pause();
            }
        }
    }

    /** Changes what the stream receives, now and after any reconnect. */
    public function setFilter(?string $agentId = null, ?array $types = null): void
    {
        $this->agentId = $agentId;
        $this->types = $types;
        try {
            $this->ws?->sendText(json_encode(['op' => 'filter', 'agent_id' => $agentId, 'types' => $types]));
        } catch (\Throwable) {
            // the reconnect sends it
        }
    }

    public function close(): void
    {
        $this->closed = true;
        $this->drop();
    }

    private function connect(): void
    {
        $body = array_filter(['agent_id' => $this->agentId, 'types' => $this->types, 'after' => $this->lastEventId], fn($v) => $v !== null && $v !== []);
        try {
            $link = $this->t->request('POST', '/stream', $body ?: new \stdClass(), retry: true);
            $this->ws = new WebSocketClient($link['url']);
        } catch (AuthenticationError | InvalidRequestError | NotFoundError $e) {
            $this->closed = true;
            throw $e; // a bad key or filter doesn't get better by trying again
        } catch (ShoalException) {
            $this->pause();
        }
    }

    private function drop(): void
    {
        $this->ws?->close();
        $this->ws = null;
    }

    private function pause(): void
    {
        usleep((int) ($this->backoff * (0.5 + mt_rand() / mt_getrandmax() / 2) * 1e6));
        $this->backoff = min($this->backoff * 2, 30.0);
    }
}
