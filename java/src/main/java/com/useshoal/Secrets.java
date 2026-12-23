package com.useshoal;

import java.util.List;
import java.util.Map;

/** Secrets by name. Values go in and are never returned. */
public final class Secrets {
    private final Transport t;
    private final String base;

    Secrets(Transport t, String base) {
        this.t = t;
        this.base = base;
    }

    /** Stores a value; kind is "value" or "totp". Returns the secret's name, kind, scope and updated_at. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> set(String name, String value, String kind) {
        return (Map<String, Object>) t.request("PUT", base + "/" + Transport.enc(name), Map.of("value", value, "kind", kind == null ? "value" : kind), null, null);
    }

    public Map<String, Object> set(String name, String value) {
        return set(name, value, "value");
    }

    /** The names that can be used. */
    public List<Map<String, Object>> list() {
        return new Data(t.request("GET", base, null, null, null)).list("data");
    }

    public void delete(String name) {
        t.request("DELETE", base + "/" + Transport.enc(name), null, null, null);
    }
}
