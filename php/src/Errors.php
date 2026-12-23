<?php

declare(strict_types=1);

namespace Shoal;

/** Every error the SDK throws. Catch a subclass for one kind. */
class ShoalException extends \RuntimeException
{
    public function __construct(
        string $message,
        public readonly int $status = 0,
        public readonly ?string $errorCode = null,
        public readonly mixed $body = null,
    ) {
        parent::__construct($message, $status);
    }

    /** The exception for an API error answer. */
    public static function fromResponse(int $status, mixed $body): self
    {
        $err = is_array($body) && isset($body['error']) && is_array($body['error']) ? $body['error'] : [];
        $code = isset($err['code']) ? (string) $err['code'] : null;
        $message = isset($err['message']) ? (string) $err['message'] : "Shoal answered $status";
        $class = match (true) {
            $status === 401 || $status === 403 => AuthenticationError::class,
            $status === 404 => NotFoundError::class,
            $status === 409 => ConflictError::class,
            $status === 422 => RefusedError::class,
            $status === 503 => NotAvailableError::class,
            $status >= 400 && $status < 500 => InvalidRequestError::class,
            default => self::class,
        };
        return new $class($message, $status, $code, $body);
    }
}

class AuthenticationError extends ShoalException {}
class InvalidRequestError extends ShoalException {}
class NotFoundError extends ShoalException {}
class ConflictError extends ShoalException {}
/** Kode refused a setting (an MCP header naming an unset secret, the agent off). The message says why. */
class RefusedError extends ShoalException {}
class NotAvailableError extends ShoalException {}
class ConnectionError extends ShoalException {}
class SignatureError extends ShoalException {}

class RunFailedError extends ShoalException
{
    public function __construct(public readonly Run $run)
    {
        parent::__construct("Run {$run->id} {$run->state}" . ($run->error ? ": {$run->error}" : ''));
    }
}

class RunTimeoutError extends ShoalException
{
    public function __construct(public readonly Run $run)
    {
        parent::__construct("Run {$run->id} was still {$run->state} when the wait ended");
    }
}
