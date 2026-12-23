package com.useshoal;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Reads typed fields out of a parsed JSON object. */
class Data {
    final Map<String, Object> m;

    @SuppressWarnings("unchecked")
    Data(Object o) {
        this.m = o instanceof Map<?, ?> map ? (Map<String, Object>) map : Collections.emptyMap();
    }

    String str(String k) {
        Object v = m.get(k);
        return v == null ? null : v.toString();
    }

    boolean bool(String k) {
        return Boolean.TRUE.equals(m.get(k));
    }

    Long num(String k) {
        Object v = m.get(k);
        return v instanceof Number n ? n.longValue() : null;
    }

    @SuppressWarnings("unchecked")
    <T> List<T> list(String k) {
        Object v = m.get(k);
        return v instanceof List<?> l ? (List<T>) l : Collections.emptyList();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> map(String k) {
        Object v = m.get(k);
        return v instanceof Map<?, ?> map ? (Map<String, Object>) map : Collections.emptyMap();
    }
}
