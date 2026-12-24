<?php

declare(strict_types=1);

namespace Shoal;

/** A computer's files: upload bytes, download them. Upload an image, then hand it to the agent with run(files: [...]). */
final class Files
{
    public function __construct(private readonly Transport $t, private readonly string $path)
    {
    }

    /** Writes $data (bytes) to $path on the computer, making folders as needed; up to 25 MB. ['path', 'size']. */
    public function upload(string $path, string $data): array
    {
        return $this->t->request('PUT', $this->path, null, ['path' => $path], null, $data);
    }

    public function download(string $path): string
    {
        return (string) $this->t->request('GET', $this->path, null, ['path' => $path], null, null, true);
    }
}
