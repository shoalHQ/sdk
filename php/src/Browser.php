<?php

declare(strict_types=1);

namespace Shoal;

/**
 * A computer's browser, driven from your code: the same actions Shoal's agent has. Name an element by 'ref' (from
 * snapshot), 'text', or 'x' and 'y'. A stopped browser starts for an action.
 */
final class Browser
{
    /** Just above the longest wait an action may hold for on the computer (wait_for, ask_human). */
    private const ACTION_TIMEOUT = 130.0;

    public function __construct(private readonly Transport $t, private readonly string $path)
    {
    }

    /** ['state', 'tabs', 'controller' ('agent' or 'person'), 'running_since', 'last_active_at', ...] */
    public function status(): array
    {
        return $this->t->request('GET', $this->path);
    }

    public function start(): array
    {
        return $this->t->request('POST', $this->path . '/start', new \stdClass());
    }

    public function stop(): array
    {
        return $this->t->request('POST', $this->path . '/stop', new \stdClass());
    }

    /**
     * A page a person can open or embed for 10 minutes, to watch or to take control: ['url', 'socket_url', 'token',
     * 'mode', 'expires_at', 'viewport', 'restarted']. $viewport (width, height, mobile?, touch?, scale?) restarts the
     * browser when it changes.
     */
    public function liveView(string $mode = 'view', ?array $viewport = null): array
    {
        $body = ['mode' => $mode];
        if ($viewport !== null) {
            $body['viewport'] = $viewport;
        }
        return $this->t->request('POST', $this->path . '/live_view', $body);
    }

    /** One action, such as act('click', ['text' => 'Sign in']), answered as the browser gives it. */
    public function act(string $action, array $fields = []): array
    {
        return $this->t->request('POST', $this->path . '/actions', ['action' => $action] + $fields, timeout: self::ACTION_TIMEOUT);
    }

    public function goto(string $url): array
    {
        return $this->act('navigate', ['url' => $url]);
    }

    /** The page as text, each control with a ref to act on. */
    public function snapshot(array $fields = []): array
    {
        return $this->act('snapshot', $fields);
    }

    public function click(array $target): array
    {
        return $this->act('click', $target);
    }

    public function type(string $value, array $target, bool $submit = false): array
    {
        return $this->act('type', ['value' => $value, 'submit' => $submit] + $target);
    }

    public function readText(array $fields = []): array
    {
        return $this->act('read_text', $fields);
    }

    public function tabs(): array
    {
        return $this->act('tabs');
    }

    /** The page as an image's bytes. */
    public function screenshot(bool $full = false, string $format = 'png'): string
    {
        $r = $this->act('screenshot', ['full' => $full, 'format' => $format]);
        return (string) base64_decode((string) ($r['data'] ?? ''), true);
    }
}
