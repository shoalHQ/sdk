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
    public function request(string $method, string $path, mixed $body = null, array $query = [], ?bool $retry = null, ?string $bytes = null, bool $raw = false): mixed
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
            CURLOPT_TIMEOUT_MS => (int) ($this->timeout * 1000),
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

    protected function pause(int $attempt): void
    {
        $ms = min(8000, 500 * (2 ** $attempt)) * (0.5 + mt_rand() / mt_getrandmax() / 2);
        usleep((int) ($ms * 1000));
    }
}
