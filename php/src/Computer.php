<?php

declare(strict_types=1);

namespace Shoal;

/**
 * One agent's computer. Get it with Shoal::computer().
 *
 * @property-read string $id
 * @property-read string $agent_id
 * @property-read string $status        "working" when a tool ran in the last two minutes, else "idle"
 * @property-read ?string $blueprint
 * @property-read string $size
 * @property-read array $labels
 * @property-read bool $internet
 * @property-read bool $stop_when_idle
 * @property-read bool $upgrade_available
 * @property-read ?int $storage_bytes
 * @property-read array $metadata
 * @property-read ?string $mcp_url
 * @property-read ?string $mcp_key       opens this computer's MCP server and no other
 * @property-read ?string $rap_url
 * @property-read string $created_at
 */
class Computer
{
    private array $data;
    public readonly Secrets $secrets;

    public function __construct(private readonly Transport $t, mixed $data)
    {
        $this->data = is_array($data) ? $data : [];
        $this->secrets = new Secrets($t, $this->path() . '/secrets');
    }

    public function __get(string $name): mixed
    {
        return $this->data[$name] ?? null;
    }

    public function __isset(string $name): bool
    {
        return isset($this->data[$name]);
    }

    /** Every field as the API returned it. */
    public function toArray(): array
    {
        return $this->data;
    }

    private function path(): string
    {
        return '/computers/' . rawurlencode((string) ($this->data['agent_id'] ?? ''));
    }

    /** The agent Shoal runs on this computer: its settings, MCP servers, skills and runs. */
    public function agent(): Agent
    {
        return new Agent($this->t, $this->path());
    }

    /** This computer's events as they happen: see Shoal::stream(). */
    public function stream(?array $types = null, ?string $after = null, ?callable $onConnect = null): EventStream
    {
        return new EventStream($this->t, (string) $this->agent_id, $types, $after, $onConnect ? \Closure::fromCallable($onConnect) : null);
    }

    public function refresh(): static
    {
        $this->data = $this->t->request('GET', $this->path());
        return $this;
    }

    /** Changes size, internet, stop_when_idle or metadata. The size only changes while it is stopped. */
    public function update(array $changes): static
    {
        $this->data = $this->t->request('PATCH', $this->path(), $changes, retry: true);
        return $this;
    }

    /** Moves a stopped computer to its blueprint's newest image. Files and data stay. */
    public function upgrade(): static
    {
        $this->data = $this->t->request('POST', $this->path() . '/upgrade');
        return $this;
    }

    /** Deletes the computer and everything on it. The agent id can be used again afterwards. */
    public function delete(): void
    {
        $this->t->request('DELETE', $this->path());
    }

    /** The computer's MCP server for your agent: ['url', 'headers', 'transport']. */
    public function mcp(): array
    {
        if (empty($this->data['mcp_url'])) {
            throw new NotAvailableError("This computer isn't serving tools yet. Try again in a moment.", 503, 'not_available');
        }
        // The computer's own key opens this computer only; give an agent that, not your API key.
        $key = $this->data['mcp_key'] ?? $this->t->apiKey;
        return ['url' => $this->data['mcp_url'], 'headers' => ['Authorization' => "Bearer $key"], 'transport' => 'streamable_http'];
    }
}
