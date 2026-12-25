<?php

declare(strict_types=1);

namespace Shoal;

/** Sends requests, retrying the ones that are safe to repeat. */
class Transport
{
    private const RETRY_ON = [429, 500, 502, 504];

    public function __construct(
        public readonly string $apiKey,
        private readonly string $baseUrl,
        private readonly float $timeout = 30.0,
        private readonly int $maxRetries = 2,
    ) {}

    /** $bytes is sent as the body in place of JSON; with $raw the answer's body comes back as it is, not parsed. */
    /** This request's timeout in seconds, in place of the client's (a browser action may wait on the page). */
    protected ?float $callTimeout = null;

    public function request(string $method, string $path, mixed $body = null, array $query = [], ?bool $retry = null, ?string $bytes = null, bool $raw = false, ?float $timeout = null): mixed
    {
        $before = $this->callTimeout;
        $this->callTimeout = $timeout;
        try {
            return $this->requestOnce($method, $path, $body, $query, $retry, $bytes, $raw);
        } finally {
            $this->callTimeout = $before;
        }
    }

    private function requestOnce(string $method, string $path, mixed $body, array $query, ?bool $retry, ?string $bytes, bool $raw): mixed
    {
        $safe = $retry ?? in_array($method, ['GET', 'PUT', 'DELETE'], true);
        $attempts = $safe ? $this->maxRetries + 1 : 1;
        $query = array_filter($query, fn($v) => $v !== null && $v !== '');
        $url = rtrim($this->baseUrl, '/') . $path . ($query ? '?' . http_build_query($query, '', '&', PHP_QUERY_RFC3986) : '');
        $type = $bytes !== null ? 'application/octet-stream' : 'application/json';
        $payload = $bytes ?? ($body === null ? null : json_encode($body, JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE | JSON_THROW_ON_ERROR));
        for ($attempt = 0; ; $attempt++) {
            try {
                [$status, $text] = $this->send($method, $url, $payload, $type);
            } catch (ConnectionError $e) {
                if ($attempt + 1 < $attempts) {
                    $this->pause($attempt);
                    continue;
                }
                throw $e;
            }
            if (in_array($status, self::RETRY_ON, true) && $attempt + 1 < $attempts) {
                $this->pause($attempt);
                continue;
            }
            if ($raw && $status < 400) {
                return $text;
            }
            if ($status === 204 || $text === '') {
                $parsed = null;
            } else {
                $parsed = json_decode($text, true);
                if ($parsed === null && json_last_error() !== JSON_ERROR_NONE) {
                    $parsed = $text;
                }
            }
            if ($status >= 400) {
                throw ShoalException::fromResponse($status, $parsed);
            }
            return $parsed;
        }
    }

    /** One HTTP exchange: [status, body]. Tests replace it. */
    protected function send(string $method, string $url, ?string $payload, string $type = 'application/json'): array
    {
        $headers = [
            'Authorization: Bearer ' . $this->apiKey,
            'User-Agent: shoal-php/' . Shoal::VERSION,
            'Accept: application/json',
        ];
        if ($payload !== null) {
            $headers[] = 'Content-Type: ' . $type;
        }
        $ch = curl_init($url);
        curl_setopt_array($ch, [
            CURLOPT_CUSTOMREQUEST => $method,
            CURLOPT_RETURNTRANSFER => true,
            CURLOPT_HTTPHEADER => $headers,
            CURLOPT_TIMEOUT_MS => (int) (($this->callTimeout ?? $this->timeout) * 1000),
            CURLOPT_CONNECTTIMEOUT_MS => (int) (min($this->timeout, 10) * 1000),
        ]);
        if ($payload !== null) {
            curl_setopt($ch, CURLOPT_POSTFIELDS, $payload);
        }
        $text = curl_exec($ch);
        if ($text === false) {
            $err = curl_error($ch);
            curl_close($ch);
            throw new ConnectionError("Couldn't reach Shoal: $err");
        }
        $status = (int) curl_getinfo($ch, CURLINFO_RESPONSE_CODE);
        curl_close($ch);
        return [$status, (string) $text];
    }

    /**
     * A server-sent event stream: yields [event, data] for each frame, comments skipped. Stop iterating to close it.
     *
     * @return \Generator<int, array{0: string, 1: string}>
     */
    public function sse(string $path, int $after = 0): \Generator
    {
        $url = rtrim($this->baseUrl, '/') . $path . '?after=' . $after;
        $headers = [
            'Authorization: Bearer ' . $this->apiKey,
            'User-Agent: shoal-php/' . Shoal::VERSION,
            'Accept: text/event-stream',
            'Last-Event-ID: ' . $after,
        ];
        $buf = '';
        foreach ($this->chunks($url, $headers) as $chunk) {
            $buf .= str_replace(["\r\n", "\r"], "\n", $chunk);
            while (($at = strpos($buf, "\n\n")) !== false) {
                $frame = self::frame(substr($buf, 0, $at));
                $buf = substr($buf, $at + 2);
                if ($frame !== null) {
                    yield $frame;
                }
            }
        }
        $frame = self::frame($buf);
        if ($frame !== null) {
            yield $frame;
        }
    }

    /** One frame's [event, data], or null for a frame of comments only. */
    public static function frame(string $raw): ?array
    {
        $event = 'message';
        $data = [];
        foreach (explode("\n", $raw) as $line) {
            if ($line === '' || $line[0] === ':') {
                continue;
            }
            [$name, $value] = array_pad(explode(':', $line, 2), 2, '');
            $value = str_starts_with($value, ' ') ? substr($value, 1) : $value;
            if ($name === 'event') {
                $event = $value;
            } elseif ($name === 'data') {
                $data[] = $value;
            }
        }
        return !$data && $event === 'message' ? null : [$event, implode("\n", $data)];
    }

    /**
     * A GET whose answer comes chunk by chunk, as it arrives. Throws for an error answer. Tests replace it.
     *
     * @return \Generator<int, string>
     */
    protected function chunks(string $url, array $headers): \Generator
    {
        $buf = '';
        $status = 0;
        $ch = curl_init($url);
        curl_setopt_array($ch, [
            CURLOPT_HTTPHEADER => $headers,
            // No overall timeout: a stream lasts as long as the run, and the server sends a comment every 15 s.
            CURLOPT_CONNECTTIMEOUT_MS => (int) (min($this->timeout, 10) * 1000),
            CURLOPT_HEADERFUNCTION => function ($ch, string $h) use (&$status): int {
                if (preg_match('#^HTTP/\S+ (\d{3})#', $h, $m)) {
                    $status = (int) $m[1];
                }
                return strlen($h);
            },
            CURLOPT_WRITEFUNCTION => function ($ch, string $data) use (&$buf): int {
                $buf .= $data;
                return strlen($data);
            },
        ]);
        $mh = curl_multi_init();
        curl_multi_add_handle($mh, $ch);
        try {
            do {
                $st = curl_multi_exec($mh, $running);
                if ($running) {
                    curl_multi_select($mh, 1.0);
                }
                if ($status > 0 && $status < 400 && $buf !== '') {
                    $out = $buf;
                    $buf = '';
                    yield $out;
                }
            } while ($running && $st === CURLM_OK);
            $info = curl_multi_info_read($mh);
            if ($info && $info['result'] !== CURLE_OK) {
                throw new ConnectionError("Couldn't reach Shoal: " . curl_strerror($info['result']));
            }
            if ($status >= 400) {
                $parsed = json_decode($buf, true);
                throw ShoalException::fromResponse($status, $parsed ?? $buf);
            }
            if ($buf !== '') {
                yield $buf;
            }
        } finally {
            curl_multi_remove_handle($mh, $ch);
            curl_close($ch);
            curl_multi_close($mh);
        }
    }

    protected function pause(int $attempt): void
    {
        $ms = min(8000, 500 * (2 ** $attempt)) * (0.5 + mt_rand() / mt_getrandmax() / 2);
        usleep((int) ($ms * 1000));
    }
}
