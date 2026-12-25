# Shoal for PHP

Give each of your AI agents its own computer. PHP 8.1 or later, with the curl and json extensions.

```sh
composer require useshoal/shoal
```

## Start

```php
$shoal = new Shoal\Shoal();                          // reads SHOAL_API_KEY

// The same agent id always gets the same computer.
$pc = $shoal->computer('agent-0042', ['blueprint' => 'bookkeeper']);

// Hand your agent the computer's MCP server.
$mcp = $pc->mcp();                                   // ['url', 'headers', 'transport']

$pc->secrets->set('STRIPE_KEY', getenv('STRIPE_KEY'));
```

## Shoal's agent

Every computer can run an agent of its own, with your organization's model key.

```php
$agent = $pc->agent();
$agent->configure([
    'provider' => 'openai',
    'model' => 'gpt-5',
    'instructions' => 'You keep the books for Acme.',
    'wake_on' => ['mail'],
]);

echo $agent->ask("Summarise today's mail");

$run = $agent->run('Pay the open invoices')->wait();  // stops at "question" and "approval" too
$pc->files()->upload('uploads/receipt.png', file_get_contents('receipt.png'));  // images and other files
$agent->run('What is the total?', null, ['uploads/receipt.png']);
foreach ($run->messages() as $m) echo "{$m['from']}: {$m['text']}\n";  // the conversation
if ($run->state === 'question') {
    $run->reply(null, 'Tuesday');
}
if ($run->state === 'approval') {
    $run->approve();
}
foreach ($run->follow() as $step) {
    echo "{$step['kind']}: " . ($step['text'] ?? '') . "\n";
}
```

MCP servers and skills:

```php
$pc->setMcpServers([[   // the computer's: code mode and the agent call them
    'name' => 'crm',
    'url' => 'https://crm.example.com/mcp',
    'headers' => ['Authorization' => 'Bearer {{secret:CRM_TOKEN}}'],
]]);

$agent->setSkills([['name' => 'reply-style', 'content' => 'Answer in two lines.', 'always' => true]]);
```

## The reply as it is written

Follow a run live: each step, and between them the reply as the model writes it. It ends when the run stops or waits for a person.

```php
foreach ($run->stream() as $e) {
    if ($e['type'] === 'text' && $e['thread'] === 'main') echo $e['text'];
}
```

## The browser

Drive the computer's browser from your code, with the same actions Shoal's agent has: `act(action, …)` runs any of them, and the common ones have their own methods. A stopped browser starts for an action.

```php
$b = $pc->browser();
$b->goto('https://news.ycombinator.com');
$page = $b->snapshot(); // the page as text, with refs
$b->click(['text' => 'new']);
$png = $b->screenshot();
```

## Live events

One WebSocket, kept open by the SDK: it pings, reconnects, and picks up after the last event it received.

```php
foreach ($shoal->stream(types: ['mail.received', 'agent.*']) as $event) {
    echo $event['type'], ' ', json_encode($event['data']), "\n";
}
```

`$pc->stream()` is one computer's events.

## Callbacks

```php
$event = Shoal\Callbacks::verify(
    file_get_contents('php://input'),
    $_SERVER['HTTP_SHOAL_SIGNATURE'] ?? null,
    getenv('SHOAL_CALLBACK_SECRET'),
);
```

## Errors

Every error is a `Shoal\ShoalException`; catch the one you care about: `AuthenticationError`, `InvalidRequestError`,
`NotFoundError`, `ConflictError`, `RefusedError`, `NotAvailableError`, `ConnectionError`, `SignatureError`,
`RunFailedError`, `RunTimeoutError`. `$e->status`, `$e->errorCode` and `$e->body` carry what the API returned.

## Without Composer

```php
require 'path/to/sdk/php/src/autoload.php';
```

## Tests

```sh
php tests/run.php
```
