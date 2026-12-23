package com.useshoal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Checks callbacks really came from Shoal. */
public final class Callbacks {
    private Callbacks() {}

    /**
     * Checks a callback, then parses it. {@code body} is the raw request body (before any JSON parsing),
     * {@code signature} the Shoal-Signature header and {@code secret} your callback signing secret (whsec_...) from
     * Settings → Callback. Calls older than {@code tolerance} are refused. Throws {@link ShoalException.Signature}.
     */
    public static Map<String, Object> verify(String body, String signature, String secret, Duration tolerance) {
        if (signature == null || signature.isEmpty()) throw new ShoalException.Signature("No Shoal-Signature header");
        String t = null, v1 = null;
        for (String part : signature.split(",")) {
            int eq = part.indexOf('=');
            if (eq < 0) continue;
            String k = part.substring(0, eq).trim(), v = part.substring(eq + 1);
            if (k.equals("t")) t = v;
            if (k.equals("v1")) v1 = v;
        }
        if (t == null || v1 == null || !t.matches("\\d+")) throw new ShoalException.Signature("Malformed Shoal-Signature header");
        byte[] expected;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            expected = mac.doFinal((t + "." + body).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new ShoalException.Signature("Couldn't compute the signature: " + e.getMessage());
        }
        byte[] got;
        try {
            got = HexFormat.of().parseHex(v1);
        } catch (IllegalArgumentException e) {
            throw new ShoalException.Signature("Malformed Shoal-Signature header");
        }
        if (!MessageDigest.isEqual(expected, got))
            throw new ShoalException.Signature("Signature doesn't match. Check you're using this organization's signing secret and the raw body.");
        if (Math.abs(System.currentTimeMillis() - Long.parseLong(t)) > tolerance.toMillis())
            throw new ShoalException.Signature("Callback is too old");
        return new Data(Json.parse(body)).m;
    }

    /** With a five-minute tolerance. */
    public static Map<String, Object> verify(String body, String signature, String secret) {
        return verify(body, signature, secret, Duration.ofMinutes(5));
    }
}
