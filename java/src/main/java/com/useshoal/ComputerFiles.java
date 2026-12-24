package com.useshoal;

import java.util.Map;

/** A computer's files: upload bytes, download them. Upload an image, then hand it to the agent with run(input, files). */
public final class ComputerFiles {
    private final Transport t;
    private final String path;

    ComputerFiles(Transport t, String path) {
        this.t = t;
        this.path = path;
    }

    /** Writes data to path on the computer, making folders as needed; up to 25 MB. { path, size }. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> upload(String path, byte[] data) {
        return (Map<String, Object>) t.bytes("PUT", this.path, data, Map.of("path", path));
    }

    public byte[] download(String path) {
        return t.raw("GET", this.path, Map.of("path", path));
    }
}
