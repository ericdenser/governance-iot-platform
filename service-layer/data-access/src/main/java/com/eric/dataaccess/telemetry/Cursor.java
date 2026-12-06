package com.eric.dataaccess.telemetry;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

// Position after the last raw row sent: its time and device; opaque to the client
public record Cursor(Instant time, String deviceId) {

    public String encode() {
        long nanos = time.getEpochSecond() * 1_000_000_000L + time.getNano();
        return encodeRaw(nanos + "|" + deviceId);
    }

    static String encodeRaw(String raw) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public static Cursor decode(String token) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
            int bar = raw.indexOf('|');
            long nanos = Long.parseLong(raw.substring(0, bar));
            String device = Ids.check(raw.substring(bar + 1), "cursor");
            return new Cursor(Instant.ofEpochSecond(Math.floorDiv(nanos, 1_000_000_000L), Math.floorMod(nanos, 1_000_000_000L)), device);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Cursor inválido");
        }
    }
}
