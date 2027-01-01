<?php

declare(strict_types=1);

namespace Shoal;

/**
 * The Shoal API: give each of your AI agents its own computer.
 *
 *     $shoal = new Shoal\Shoal();                   // reads SHOAL_API_KEY
 *     $pc = $shoal->computer('agent-0042', ['blueprint' => 'bookkeeper']);
 */
class Shoal
{
    public const VERSION = '0.3.11';
    public const DEFAULT_BASE_URL = 'https://dev.useshoal.com/api/v1';

    public readonly Transport $transport;
    /** Secrets for every computer in the organization. */
    public readonly Secrets $secrets;
    public readonly Blueprints $blueprints;

    public function __construct(
        ?string $apiKey = null,
        ?string $baseUrl = null,
        float $timeout = 30.0,
        int $maxRetries = 2,
        ?Transport $transport = null,
    ) {
        if ($transport === null) {
            $apiKey ??= getenv('SHOAL_API_KEY') ?: null;
            if (!$apiKey) {
                throw new ShoalException('Pass apiKey or set SHOAL_API_KEY. Create a key in the dashboard under Settings → API keys.');
            }
            $baseUrl ??= getenv('SHOAL_BASE_URL') ?: self::DEFAULT_BASE_URL;
            $transport = new Transport($apiKey, $baseUrl, $timeout, $maxRetries);
        }
        $this->transport = $transport;
        $this->secrets = new Secrets($transport, '/secrets');
        $this->blueprints = new Blueprints($transport);
    }

    /**
     * The computer for this agent id. The first call creates it with these options (blueprint, labels,
     * internet, mail_allow, metadata); every later call returns the same computer unchanged.
     */
    public function computer(string $agentId, array $options = []): Computer
    {
        return new Computer($this->transport, $this->transport->request('POST', '/computers', ['agent_id' => $agentId] + $options, retry: true));
    }

    /** The computer for this agent id, without creating one. Throws NotFoundError. */
    public function getComputer(string $agentId): Computer
    {
        return new Computer($this->transport, $this->transport->request('GET', '/computers/' . rawurlencode($agentId)));
    }

    /** @return \Generator<Computer> every computer, in agent id order; with a label, only those that carry it. */
    public function computers(?string $label = null): \Generator
    {
        $after = null;
        do {
            $page = $this->transport->request('GET', '/computers', query: ['label' => $label, 'limit' => 100, 'after' => $after]);
            foreach ($page['data'] ?? [] as $row) {
                yield new Computer($this->transport, $row);
            }
            $after = $page['next'] ?? null;
        } while ($after);
    }

    /** One page of events, newest first: ['data' => [...], 'next' => ...]. Pass next as before for the following page. */
    public function events(?string $agentId = null, ?string $type = null, ?string $before = null, int $limit = 50): array
    {
        return $this->transport->request('GET', '/events', query: ['agent_id' => $agentId, 'type' => $type, 'before' => $before, 'limit' => $limit]);
    }

    /**
     * Events as they happen, over a WebSocket the SDK keeps open and reconnects: see EventStream. $types names
     * event types ('mail.received') or families ('agent.*'); $after an event id to start after.
     */
    public function stream(?string $agentId = null, ?array $types = null, ?string $after = null, ?callable $onConnect = null): EventStream
    {
        return new EventStream($this->transport, $agentId, $types, $after, $onConnect ? \Closure::fromCallable($onConnect) : null);
    }

    /**
     * A short-lived token for one computer, to hand to an app: it can use the computer's MCP server, drive its agent and open its live events, and nothing else in the organization.
     * Returns ['token', 'expires_at', 'agent_id', 'mcp_url']. $ttlSecs is 60 to 86400.
     */
    public function computerSession(string $agentId, int $ttlSecs = 3600): array
    {
        return $this->transport->request('POST', '/computers/' . rawurlencode($agentId) . '/sessions', ['ttl_secs' => $ttlSecs]);
    }

    /**
     * A connect link for live events, good for one minute, to hand to an app or browser: ['url', 'expires_at'].
     * The app opens it with the mobile or browser SDK and never sees your key. The agent and types are signed
     * into the link, so it can never receive more.
     */
    public function streamLink(?string $agentId = null, ?array $types = null, ?string $after = null): array
    {
        $body = array_filter(['agent_id' => $agentId, 'types' => $types, 'after' => $after], fn($v) => $v !== null && $v !== []);
        return $this->transport->request('POST', '/stream', $body ?: new \stdClass(), retry: true);
    }

    /** A month's usage and cost. $month is YYYY-MM (null: this month); $by is null, 'day' or 'computer'. */
    public function usage(?string $month = null, ?string $by = null): array
    {
        return $this->transport->request('GET', '/usage', query: ['month' => $month, 'by' => $by]);
    }

    public function invoices(): array
    {
        return $this->transport->request('GET', '/invoices')['data'] ?? [];
    }
}

/** Secrets by name. Values go in and are never returned. */
class Secrets
{
    public function __construct(private readonly Transport $t, private readonly string $base) {}

    /** $kind is 'value' or 'totp'. */
    public function set(string $name, string $value, string $kind = 'value'): array
    {
        return $this->t->request('PUT', $this->base . '/' . rawurlencode($name), ['value' => $value, 'kind' => $kind]);
    }

    /** The names that can be used. */
    public function list(): array
    {
        return $this->t->request('GET', $this->base)['data'] ?? [];
    }

    public function delete(string $name): void
    {
        $this->t->request('DELETE', $this->base . '/' . rawurlencode($name));
    }
}

class Blueprints
{
    public function __construct(private readonly Transport $t) {}

    public function list(): array
    {
        return $this->t->request('GET', '/blueprints')['data'] ?? [];
    }

    public function get(string $slug): array
    {
        return $this->t->request('GET', '/blueprints/' . rawurlencode($slug));
    }

    /** Creates or updates one: description, tools, internet, mail_allow and secret_names. */
    public function put(string $slug, array $spec): array
    {
        return $this->t->request('PUT', '/blueprints/' . rawurlencode($slug), $spec);
    }
}
