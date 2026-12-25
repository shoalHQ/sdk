<?php

declare(strict_types=1);

namespace Shoal;

/**
 * The agent Shoal runs on a computer, with your organization's model key.
 *
 *     $pc->agent()->configure(['provider' => 'openai', 'model' => 'gpt-5', 'wake_on' => ['mail']]);
 *     echo $pc->agent()->ask("Summarise today's mail");
 *
 * Settings use the API's field names: provider, model, instructions, effort, limits, wake_on, schedules,
 * ask_before, approval_timeout_secs, helpers, skills.
 */
class Agent
{
    /** The events meant for a person, as an app shows them. A stream link for an app carries only these. */
    public const APP_EVENTS = ['agent.said', 'agent.question', 'agent.needs_approval', 'agent.answered', 'agent.failed', 'agent.sent'];

    private readonly string $path;
    public readonly string $runsPath;

    public function __construct(public readonly Transport $t, string $computerPath)
    {
        $this->path = $computerPath . '/agent';
        $this->runsPath = $computerPath . '/runs';
    }

    /** ['enabled', 'settings' (null while off), 'mcp_servers']. */
    public function get(): array
    {
        return $this->t->request('GET', $this->path);
    }

    /** Replaces every setting and turns the agent on. provider and model are required. */
    public function configure(array $settings): array
    {
        return $this->t->request('PUT', $this->path, $settings);
    }

    /** Changes only the settings given; the rest stay. Turns the agent on. */
    public function update(array $settings): array
    {
        return $this->t->request('PATCH', $this->path, $settings, retry: true);
    }

    /** Turns the agent off. Its runs stay readable. */
    public function turnOff(): void
    {
        $this->t->request('DELETE', $this->path);
    }

    /** The computer's remote MCP servers. @deprecated Use Computer::mcpServers(), the same list. */
    public function mcpServers(): array
    {
        return $this->t->request('GET', $this->path . '/mcp')['servers'] ?? [];
    }

    /** @deprecated Use Computer::setMcpServers(), the same list. */
    public function setMcpServers(array $servers): array
    {
        return $this->t->request('PUT', $this->path . '/mcp', ['servers' => $servers])['servers'] ?? [];
    }

    public function skills(): array
    {
        return $this->t->request('GET', $this->path . '/skills')['skills'] ?? [];
    }

    /** Replaces them: each ['name', 'description', 'content', 'enabled', 'always']. The agent must be on. */
    public function setSkills(array $skills): array
    {
        return $this->t->request('PUT', $this->path . '/skills', ['skills' => $skills])['skills'] ?? [];
    }

    /**
     * Starts a run and returns at once. Use Run::wait() for the answer. $files are up to 10 paths on the computer
     * (upload them with $pc->files() first); images go to models that can see them.
     */
    public function run(string $input = '', ?string $continueFrom = null, array $files = []): Run
    {
        $body = ['input' => $input] + ($continueFrom ? ['continue_from' => $continueFrom] : []) + ($files ? ['files' => array_values($files)] : []);
        return new Run($this, $this->t->request('POST', $this->runsPath, $body));
    }

    /** Starts a run, waits for it and returns the answer. Throws if it fails, times out or waits for an approval. */
    public function ask(string $input, float $timeout = 600): string
    {
        $run = $this->run($input)->wait($timeout);
        if ($run->state === 'approval') {
            throw new ShoalException("Run {$run->id} is waiting for an approval", 0, 'approval');
        }
        if ($run->state === 'question') {
            throw new ShoalException("Run {$run->id} asked a question and waits for the answer", 0, 'question');
        }
        return (string) $run->answer;
    }

    /** @return Run[] the latest runs, newest first */
    public function runs(int $limit = 20): array
    {
        $rows = $this->t->request('GET', $this->runsPath, query: ['limit' => $limit])['runs'] ?? [];
        return array_map(fn($r) => new Run($this, $r), $rows);
    }

    public function getRun(string $id): Run
    {
        return new Run($this, $this->t->request('GET', $this->runsPath . '/' . rawurlencode($id)));
    }
}

/**
 * One run of the computer's agent.
 *
 * @property-read string $id
 * @property-read string $state     queued, running, approval, question, waiting (answered), failed or cancelled
 * @property-read ?string $answer
 * @property-read ?string $error
 * @property-read array $approvals  steps waiting on a person: each ['id', 'tool', 'action', 'args', 'expires_at']
 * @property-read array $questions  questions it asked the person and waits on: each ['id', 'question', 'choices', 'expires_at']
 * @property-read array $helpers
 * @property-read ?array $usage
 * @property-read string $created_at
 */
class Run
{
    private const FINISHED = ['waiting', 'done', 'failed', 'cancelled'];
    private array $data;

    public function __construct(private readonly Agent $agent, mixed $data)
    {
        $this->data = is_array($data) ? $data : [];
    }

    public function __get(string $name): mixed
    {
        return $this->data[$name] ?? (in_array($name, ['approvals', 'questions', 'helpers'], true) ? [] : null);
    }

    public function toArray(): array
    {
        return $this->data;
    }

    /** True once the run has stopped. "waiting" means it answered and can be continued. */
    public function finished(): bool
    {
        return in_array($this->state, self::FINISHED, true);
    }

    private function path(): string
    {
        return $this->agent->runsPath . '/' . rawurlencode((string) $this->id);
    }

    private function load(mixed $data): static
    {
        $this->data = is_array($data) ? $data : $this->data;
        return $this;
    }

    public function refresh(): static
    {
        return $this->load($this->agent->t->request('GET', $this->path()));
    }

    /**
     * Waits until the run stops, or stops for a person: an approval (state "approval") or a question (state
     * "question"). Throws RunFailedError if it failed or was cancelled, RunTimeoutError after $timeout seconds.
     */
    public function wait(float $timeout = 600, float $poll = 2.0): static
    {
        $deadline = microtime(true) + $timeout;
        while (!$this->finished() && $this->state !== 'approval' && $this->state !== 'question') {
            if (microtime(true) >= $deadline) {
                throw new RunTimeoutError($this);
            }
            usleep((int) ($poll * 1_000_000));
            $this->refresh();
        }
        if ($this->state === 'failed' || $this->state === 'cancelled') {
            throw new RunFailedError($this);
        }
        return $this;
    }

    /** One page of steps after a cursor, waiting up to $wait seconds (at most 25) for new ones: ['events', 'next']. */
    public function events(int $after = 0, int $wait = 0): array
    {
        return $this->agent->t->request('GET', $this->path() . '/events', query: ['after' => $after, 'wait' => $wait]);
    }

    /** @return \Generator<array> each step, oldest first, until the run stops */
    public function follow(): \Generator
    {
        $after = 0;
        while (true) {
            $page = $this->events($after, 20);
            $steps = $page['events'] ?? [];
            foreach ($steps as $step) {
                yield $step;
            }
            $after = $page['next'] ?? $after;
            if (!$steps) {
                $this->refresh();
                if ($this->finished()) {
                    return;
                }
            }
        }
    }

    /**
     * The run live: each step as it happens and, between them, the reply as the model writes it. Yields arrays:
     * ['type' => 'text', 'thread', 'text'] or ['type' => 'step', 'thread', 'step']; the main agent's thread is
     * 'main'. Text pieces aren't stored: the whole reply still arrives as an 'assistant' step. Ends when the run
     * stops or waits for a person (an approval or a question), with the run refreshed.
     *
     * @return \Generator<int, array<string, mixed>>
     */
    public function stream(int $after = 0): \Generator
    {
        while (true) {
            $waits = false;
            foreach ($this->agent->t->sse($this->path() . '/events', $after) as [$event, $data]) {
                if ($event === 'delta') {
                    $d = json_decode($data, true) ?: [];
                    yield ['type' => 'text', 'thread' => $d['thread'] ?? 'main', 'text' => (string) ($d['text'] ?? '')];
                } elseif ($event === 'event') {
                    $step = json_decode($data, true) ?: [];
                    $after = $step['seq'] ?? $after;
                    yield ['type' => 'step', 'thread' => $step['thread'] ?? 'main', 'step' => $step];
                    // A step that waits for a person: the run waits too, and the stream would idle until they answer.
                    if (in_array($step['kind'] ?? '', ['approval', 'question'], true) && empty($step['decision']) && empty($step['answer'])) {
                        $waits = true;
                        break;
                    }
                } elseif ($event === 'end') {
                    $after = (json_decode($data ?: '{}', true) ?: [])['next'] ?? $after;
                }
            }
            $this->refresh();
            if ($this->finished() || $this->state === 'approval' || $this->state === 'question') {
                return;
            }
            if (!$waits) {
                usleep(500_000);
            }
        }
    }

    /**
     * This run as a conversation, oldest first: what a person should see. Each message has id, run, seq, at, from
     * ('person', 'agent' or 'shoal'), type ('message', 'question', 'approval' or 'status') and text; a question or
     * approval also says how it ended. Notes to the agent, its helpers and its tool calls are left out.
     *
     * @return list<array<string, mixed>>
     */
    public function messages(): array
    {
        return $this->agent->t->request('GET', $this->path() . '/messages')['messages'] ?? [];
    }

    /**
     * This run and the runs it carries on from (continued_from), oldest first, as one conversation:
     * ['runs' => [...], 'messages' => [...], 'more' => bool]. more is true when earlier runs were left out.
     *
     * @return array<string, mixed>
     */
    public function conversation(): array
    {
        return $this->agent->t->request('GET', $this->path() . '/conversation');
    }

    /** Sends the running agent a message, with files on the computer if you like; it reads it at its next step. */
    public function message(string $text = '', array $files = []): static
    {
        $body = ['input' => $text] + ($files ? ['files' => array_values($files)] : []);
        return $this->load($this->agent->t->request('POST', $this->path() . '/messages', $body));
    }

    public function cancel(): static
    {
        return $this->load($this->agent->t->request('POST', $this->path() . '/cancel'));
    }

    /**
     * Answers a question the agent asked (agent.question): by its id, or the only one waiting when it is null. When
     * it gave choices, the answer must be one of them. The run carries on from where it waited.
     */
    public function reply(?string $question, string $answer): static
    {
        if ($question === null) {
            $waiting = $this->questions;
            if (count($waiting) !== 1) {
                throw new ShoalException("Run {$this->id} has " . count($waiting) . ' questions waiting; pass the id of one.');
            }
            $question = (string) $waiting[0]['id'];
        }
        return $this->load($this->agent->t->request('POST', $this->path() . '/questions/' . rawurlencode($question), ['answer' => $answer]));
    }

    /** Approves a waiting step: by id, or the only one waiting when $approval is null. */
    public function approve(?string $approval = null, ?string $reason = null): static
    {
        return $this->decide('approve', $approval, $reason);
    }

    public function deny(?string $approval = null, ?string $reason = null): static
    {
        return $this->decide('deny', $approval, $reason);
    }

    private function decide(string $decision, ?string $approval, ?string $reason): static
    {
        if ($approval === null) {
            $waiting = $this->approvals;
            if (count($waiting) !== 1) {
                throw new ShoalException("Run {$this->id} has " . count($waiting) . ' approvals waiting; pass the id of one.');
            }
            $approval = (string) $waiting[0]['id'];
        }
        $body = ['decision' => $decision] + ($reason !== null ? ['reason' => $reason] : []);
        return $this->load($this->agent->t->request('POST', $this->path() . '/approvals/' . rawurlencode($approval), $body));
    }

    /** Starts a new run that carries on from this one's conversation. */
    public function followUp(string $text = '', array $files = []): Run
    {
        return $this->agent->run($text, (string) $this->id, $files);
    }
}
