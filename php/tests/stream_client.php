<?php

// The PHP side of testserver/drive.py: prints "ready", then "got <type> <n>" per event.
require __DIR__ . '/../src/autoload.php';

$shoal = new Shoal\Shoal(baseUrl: getenv('SHOAL_TEST_STREAM_URL'));
$ready = false;
foreach ($shoal->stream(agentId: 'a1', onConnect: function () use (&$ready) {
    if (!$ready) {
        echo "ready\n";
    }
    $ready = true;
}) as $e) {
    echo "got {$e['type']} {$e['data']['n']}\n";
}
