<?php

declare(strict_types=1);

// No test framework: `php tests/run.php` exits 1 on a failure.
require __DIR__ . '/../src/autoload.php';

use Shoal\{Shoal, Transport, Callbacks, ShoalException, NotFoundError, RefusedError, NotAvailableError, RunFailedError, SignatureError};

/** Answers from a route table and records each call. */
class StubTransport extends Transport
{
    public array $calls = [];

    public function __construct(private array $routes)
    {
        parent::__construct('sk_test', 'https://shoal.test/api/v1', 5, 0);
    }

    protected function send(string $method, string $url, ?string $payload, string $type = 'application/json'): array
    {
        $u = parse_url($url);
        $path = substr($u['path'], strlen('/api/v1'));
        parse_str($u['query'] ?? '', $query);
        $bytes = $type === 'application/octet-stream';
        $call = ['method' => $method, 'path' => $path, 'query' => $query, 'bytes' => $bytes ? $payload : null,
            'body' => $payload === null || $bytes ? null : json_decode($payload, true)];
        $this->calls[] = $call;
        $h = $this->routes["$method $path"] ?? null;
        [$status, $body] = $h === null ? [404, ['error' => ['code' => 'not_found', 'message' => 'no route']]] : (is_callable($h) ? $h($call) : $h);
        return [$status, $body === null ? '' : json_encode($body)];
    }

    protected function pause(int $attempt): void {}
}

$failures = 0;
function check(bool $ok, string $what): void
{
    global $failures;
    if (!$ok) {
        $failures++;
        echo "FAIL $what\n";
    }
}
function throws(string $class, callable $fn, string $what): ?Throwable
{
    try {
        $fn();
    } catch (Throwable $e) {
        check($e instanceof $class, "$what: threw " . get_class($e) . ': ' . $e->getMessage());
        return $e;
    }
    check(false, "$what: nothing thrown");
    return null;
}

$pc = ['id' => 'cmp_1', 'agent_id' => 'a1', 'status' => 'idle'];

// Computers, secrets, errors
$t = new StubTransport([
    'POST /computers' => [201, $pc],
    'PUT /computers/a1/secrets/TOKEN' => [200, ['name' => 'TOKEN']],
    'GET /computers/missing' => [404, ['error' => ['code' => 'not_found', 'message' => 'nope']]],
]);
$s = new Shoal(transport: $t);
$c = $s->computer('a1', ['blueprint' => 'books']);
check($c->agent_id === 'a1', 'agent id');
check($t->calls[0]['body']['blueprint'] === 'books', 'blueprint sent');
$c->secrets->set('TOKEN', 'v');
check($t->calls[1]['body']['kind'] === 'value', 'secret kind');
throws(NotFoundError::class, fn() => $s->getComputer('missing'), 'not found');
throws(NotAvailableError::class, fn() => $c->mcp(), 'mcp not ready');

// Agent: configure, MCP servers, skills, run through an approval, events
$states = ['running', 'approval', 'waiting'];
$t = new StubTransport([
    'POST /computers' => [200, $pc],
    'PUT /computers/a1/agent' => [200, ['enabled' => true]],
    'PUT /computers/a1/mcp-servers' => [200, ['servers' => [['name' => 'crm', 'status' => 'Ready']]]],
    'PUT /computers/a1/agent/skills' => fn($call) => [200, $call['body']],
    'POST /computers/a1/runs' => [201, ['id' => 'r1', 'state' => 'queued']],
    'GET /computers/a1/runs/r1' => function () use (&$states) {
        $st = count($states) > 1 ? array_shift($states) : $states[0];
        $run = ['id' => 'r1', 'state' => $st];
        if ($st === 'approval') $run['approvals'] = [['id' => 'ap1', 'tool' => 'browser']];
        if ($st === 'waiting') $run['answer'] = '42';
        return [200, $run];
    },
    'POST /computers/a1/runs/r1/approvals/ap1' => [200, ['id' => 'r1', 'state' => 'running']],
    'GET /computers/a1/runs/r1/events' => fn($call) => [200, [
        'events' => $call['query']['after'] === '0' ? [['seq' => 1, 'kind' => 'assistant', 'text' => 'hi']] : [],
        'next' => 1,
    ]],
]);
$computer = (new Shoal(transport: $t))->computer('a1');
$agent = $computer->agent();
$agent->configure(['provider' => 'openai', 'model' => 'm', 'wake_on' => ['mail']]);
check($t->calls[1]['body']['provider'] === 'openai', 'configure body');
$servers = $computer->setMcpServers([['name' => 'crm', 'url' => 'https://crm.test/mcp', 'headers' => ['Authorization' => 'Bearer {{secret:CRM}}']]]);
check($servers[0]['status'] === 'Ready', 'mcp status');
check($t->calls[2]['body']['servers'][0]['headers']['Authorization'] === 'Bearer {{secret:CRM}}', 'secret template sent as written');
check($agent->setSkills([['name' => 'style', 'content' => 'Be brief', 'always' => true]])[0]['name'] === 'style', 'skills');
$run = $agent->run('What is 6 x 7?')->wait(5, 0.001);
check($run->state === 'approval', 'stops for approval');
$run->approve();
check(end($t->calls)['body']['decision'] === 'approve', 'approve body');
$run->wait(5, 0.001);
check($run->answer === '42', 'answer');
$steps = iterator_to_array($run->follow(), false);
check(count($steps) === 1 && $steps[0]['text'] === 'hi', 'follow steps');

// A question stops the wait; reply answers it
$states = ['running', 'question', 'waiting'];
$t = new StubTransport([
    'POST /computers' => [200, $pc],
    'POST /computers/a1/runs' => [201, ['id' => 'r1', 'state' => 'queued']],
    'GET /computers/a1/runs/r1' => function () use (&$states) {
        $st = count($states) > 1 ? array_shift($states) : $states[0];
        $run = ['id' => 'r1', 'state' => $st];
        if ($st === 'question') $run['questions'] = [['id' => 'q1', 'question' => 'Which colour?', 'choices' => ['red', 'blue']]];
        if ($st === 'waiting') $run['answer'] = 'blue';
        return [200, $run];
    },
    'POST /computers/a1/runs/r1/questions/q1' => fn($call) => in_array($call['body']['answer'], ['red', 'blue'], true)
        ? [200, ['id' => 'r1', 'state' => 'running']]
        : [422, ['error' => ['code' => 'refused', 'message' => 'not one of the choices']]],
]);
$run = (new Shoal(transport: $t))->computer('a1')->agent()->run('Ask me a colour')->wait(5, 0.001);
check($run->state === 'question' && $run->questions[0]['choices'] === ['red', 'blue'], 'stops for a question');
throws(RefusedError::class, fn() => $run->reply('q1', 'green'), 'answer outside the choices');
$run->reply(null, 'blue');
check(end($t->calls)['path'] === '/computers/a1/runs/r1/questions/q1', 'reply path');
$run->wait(5, 0.001);
check($run->answer === 'blue', 'answer after reply');

// A run as a conversation
$msgs = [
    ['id' => 'r1:1', 'run' => 'r1', 'seq' => 1, 'from' => 'person', 'type' => 'message', 'text' => 'Book a table'],
    ['id' => 'r1:4', 'run' => 'r1', 'seq' => 4, 'from' => 'agent', 'type' => 'question', 'text' => 'Which time?',
        'question' => ['id' => 'q1', 'choices' => ['7 pm', '8:30 pm'], 'state' => 'answered', 'answer' => '8:30 pm']],
];
$t = new StubTransport([
    'POST /computers' => [200, $pc],
    'POST /computers/a1/runs' => [201, ['id' => 'r2', 'state' => 'waiting']],
    'GET /computers/a1/runs/r2/messages' => [200, ['run' => ['id' => 'r2'], 'messages' => [$msgs[0]]]],
    'GET /computers/a1/runs/r2/conversation' => [200, ['runs' => [['id' => 'r1'], ['id' => 'r2']], 'messages' => $msgs, 'more' => false]],
]);
$run = (new Shoal(transport: $t))->computer('a1')->agent()->run('Book a table');
check($run->messages()[0]['from'] === 'person', 'messages');
$convo = $run->conversation();
check(count($convo['runs']) === 2 && $convo['messages'][1]['question']['answer'] === '8:30 pm', 'conversation');
check(end($t->calls)['path'] === '/computers/a1/runs/r2/conversation', 'conversation path');

// Refusal and a failed run
$t = new StubTransport([
    'POST /computers' => [200, $pc],
    'POST /computers/a1/runs' => [422, ['error' => ['code' => 'refused', 'message' => 'agent is off']]],
    'GET /computers/a1/runs/r2' => [200, ['id' => 'r2', 'state' => 'failed', 'error' => 'model key rejected']],
]);
$agent = (new Shoal(transport: $t))->computer('a1')->agent();
throws(RefusedError::class, fn() => $agent->run('hi'), 'refused');
$e = throws(RunFailedError::class, fn() => $agent->getRun('r2')->wait(5, 0.001), 'run failed');
check($e !== null && str_contains($e->getMessage(), 'model key rejected'), 'failure reason');

// Callbacks
$body = '{"id":"evt_1","type":"mail.received","org":"acme","agent_id":"a1","created_at":"2026-12-14T00:00:00Z","data":{"x":1}}';
$sign = fn(int $ts, string $secret) => "t=$ts,v1=" . hash_hmac('sha256', "$ts.$body", $secret);
$now = (int) (microtime(true) * 1000);
check(Callbacks::verify($body, $sign($now, 'whsec_test'), 'whsec_test')['type'] === 'mail.received', 'good callback');
foreach ([$sign($now, 'whsec_other'), $sign($now - 600_000, 'whsec_test'), null, 'nonsense'] as $bad) {
    throws(SignatureError::class, fn() => Callbacks::verify($body, $bad, 'whsec_test'), 'bad callback ' . var_export($bad, true));
}

// No key
putenv('SHOAL_API_KEY');
throws(ShoalException::class, fn() => new Shoal(), 'missing key');

// Files: upload and download, and runs and messages that carry files
$t = new StubTransport([
    'POST /computers' => [200, $pc],
    'PUT /computers/a1/files' => [201, ['path' => 'uploads/r.png', 'size' => 3]],
    'POST /computers/a1/runs' => [201, ['id' => 'r1', 'state' => 'queued']],
    'POST /computers/a1/runs/r1/messages' => [200, ['id' => 'r1', 'state' => 'running']],
]);
$computer = (new Shoal(transport: $t))->computer('a1');
check($computer->files()->upload('uploads/r.png', 'png')['size'] === 3, 'upload');
check(end($t->calls)['query'] === ['path' => 'uploads/r.png'] && end($t->calls)['bytes'] === 'png', 'upload sends the bytes');
$run = $computer->agent()->run('What is this?', null, ['uploads/r.png']);
check(end($t->calls)['body'] === ['input' => 'What is this?', 'files' => ['uploads/r.png']], 'run carries files');
$run->message('', ['uploads/b.png']);
check(end($t->calls)['body'] === ['input' => '', 'files' => ['uploads/b.png']], 'message carries files');

// The run live: text as it is written, steps, picking up after the server's cap, stopping for an approval
class StreamStub extends StubTransport
{
    public array $streams = [];

    public function __construct(array $routes, private array $answers)
    {
        parent::__construct($routes);
    }

    protected function chunks(string $url, array $headers): \Generator
    {
        $this->streams[] = [$url, $headers];
        $body = array_shift($this->answers);
        // Split mid-frame, to check frames are joined across chunks.
        yield substr($body, 0, 17);
        yield substr($body, 17);
    }
}
$state = 'running';
$st = new StreamStub(['POST /computers' => [200, $pc], 'GET /computers/a1/runs/r1' => function () use (&$state) {
    return [200, ['id' => 'r1', 'state' => $state]];
}], [
    ": keep-alive\n\nevent: event\nid: 1\ndata: {\"seq\":1,\"kind\":\"input\"}\n\nevent: delta\r\ndata: {\"thread\":\"main\",\"text\":\"Hel\"}\r\n\r\nevent: delta\ndata: {\"thread\":\"main\",\"text\":\"lo\"}\n\nevent: end\ndata: {\"next\":3}\n\n",
    "event: event\ndata: {\"seq\":4,\"kind\":\"assistant\",\"text\":\"Hello\"}\n\nevent: event\ndata: {\"seq\":5,\"kind\":\"approval\",\"id\":\"ap1\"}\n\n: hold\n\n",
]);
$shoal = new Shoal('sk_test', transport: $st);
$run = $shoal->computer('a1')->agent()->getRun('r1');
$text = '';
$kinds = [];
foreach ($run->stream() as $e) {
    if ($e['type'] === 'text') {
        $text .= $e['text'];
    } else {
        $kinds[] = $e['step']['kind'];
    }
    if ($e['type'] === 'step' && $e['step']['kind'] === 'assistant') {
        $state = 'approval';
    }
}
check($text === 'Hello', "stream text: $text");
check($kinds === ['input', 'assistant', 'approval'], 'stream steps: ' . implode(',', $kinds));
check($run->state === 'approval', 'stream ends with the run refreshed');
check(str_contains($st->streams[0][0], 'after=0') && in_array('Accept: text/event-stream', $st->streams[0][1], true), 'stream asks for event-stream');
check(str_contains($st->streams[1][0], 'after=3'), 'stream picks up after the cap');
check(Transport::frame(': only a comment') === null, 'a comment frame is skipped');

// The browser: status, an action, a screenshot's bytes
$bt = new StubTransport([
    'POST /computers' => [200, $pc],
    'GET /computers/a1/browser' => [200, ['state' => 'running', 'tabs' => 1, 'controller' => 'agent']],
    'POST /computers/a1/browser/actions' => [200, ['format' => 'png', 'data' => base64_encode('PNG!'), 'bytes' => 8]],
]);
$b = (new Shoal('sk_test', transport: $bt))->computer('a1')->browser();
check($b->status()['controller'] === 'agent', 'browser status');
check($b->screenshot() === 'PNG!', 'browser screenshot bytes');

echo $failures === 0 ? "all tests passed\n" : "$failures failed\n";
exit($failures === 0 ? 0 : 1);
