<?php

declare(strict_types=1);

namespace Shoal;

/** Checks callbacks really came from Shoal. */
final class Callbacks
{
    /**
     * Checks a callback, then parses it. $body is the raw request body (file_get_contents('php://input')),
     * $signature the Shoal-Signature header and $secret your callback signing secret (whsec_...) from
     * Settings → Callback. Calls older than $tolerance seconds are refused. Throws SignatureError.
     */
    public static function verify(string $body, ?string $signature, string $secret, int $tolerance = 300): array
    {
        if (!$signature) {
            throw new SignatureError('No Shoal-Signature header');
        }
        $parts = [];
        foreach (explode(',', $signature) as $part) {
            [$k, $v] = array_pad(explode('=', $part, 2), 2, null);
            if ($v !== null) {
                $parts[trim($k)] = $v;
            }
        }
        $t = $parts['t'] ?? '';
        $v1 = $parts['v1'] ?? '';
        if (!ctype_digit($t) || $v1 === '') {
            throw new SignatureError('Malformed Shoal-Signature header');
        }
        $expected = hash_hmac('sha256', "$t.$body", $secret);
        if (!hash_equals($expected, strtolower($v1))) {
            throw new SignatureError("Signature doesn't match. Check you're using this organization's signing secret and the raw body.");
        }
        // t is in milliseconds.
        if (abs((int) (microtime(true) * 1000) - (int) $t) > $tolerance * 1000) {
            throw new SignatureError('Callback is too old');
        }
        return json_decode($body, true, flags: JSON_THROW_ON_ERROR);
    }
}
