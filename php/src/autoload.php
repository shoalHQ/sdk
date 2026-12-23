<?php

// For use without Composer: require this one file.
foreach (['Errors', 'Transport', 'Shoal', 'Computer', 'Agent', 'Callbacks', 'WebSocket'] as $file) {
    require_once __DIR__ . "/$file.php";
}
