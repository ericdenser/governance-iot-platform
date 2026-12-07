package com.eric.dataaccess.telemetry;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.eric.dataaccess.web.DataAccessLimits;

// A /telemetry request after validation; every value here is safe to place in a Flux query
public record TelemetryRequest(
        List<String> devices,
        String group,
        Instant from,
        Instant to,
        List<String> fields,
        Duration every,
        String fn,
        ZoneId tz,
        Cursor cursor) {

    private static final Pattern FIELD = Pattern.compile("[A-Za-z0-9_]{1,64}");
    private static final Pattern EVERY = Pattern.compile("(\\d{1,6})([smhd])");
    private static final Pattern TZ = Pattern.compile("[A-Za-z0-9_/+-]{1,40}");
    private static final Set<String> FNS = Set.of("mean", "min", "max", "sum", "count", "last");
    private static final Duration MIN_EVERY = Duration.ofSeconds(10);
    private static final Duration MAX_EVERY = Duration.ofDays(1);
    private static final int MAX_FIELDS = 32;

    public static TelemetryRequest parse(Map<String, String> p, DataAccessLimits limits) {
        List<String> devices = list(p.get("devices")).stream().map(d -> Ids.check(d, "devices")).distinct().toList();
        String group = p.get("group") == null ? null : Ids.check(p.get("group"), "group");
        if (devices.isEmpty() && group == null) throw bad("Informe devices ou group");
        if (devices.size() > limits.maxDevicesPerQuery()) throw bad("No máximo " + limits.maxDevicesPerQuery() + " devices por consulta");

        Instant from = instant(p.get("from"), "from");
        Instant to = instant(p.get("to"), "to");
        if (!from.isBefore(to)) throw bad("from deve ser anterior a to");
        if (Duration.between(from, to).compareTo(Duration.ofDays(limits.maxPeriodDays())) > 0)
            throw bad("Período máximo de " + limits.maxPeriodDays() + " dias");

        List<String> fields = list(p.get("fields")).stream().distinct().toList();
        if (fields.size() > MAX_FIELDS || !fields.stream().allMatch(f -> FIELD.matcher(f).matches())) throw bad("Parâmetro inválido: fields");

        Duration every = p.get("every") == null ? null : every(p.get("every"));
        if (every == null && (p.get("fn") != null || p.get("tz") != null)) throw bad("fn e tz só valem com every");
        String fn = every == null ? null : p.getOrDefault("fn", "mean");
        if (fn != null && !FNS.contains(fn)) throw bad("fn deve ser um de " + FNS);
        ZoneId tz = p.get("tz") == null ? null : zone(p.get("tz"));

        if (every != null && p.get("cursor") != null) throw bad("cursor só vale sem every");
        Cursor cursor = p.get("cursor") == null ? null : Cursor.decode(p.get("cursor"));
        if (cursor != null && (cursor.time().isBefore(from) || !cursor.time().isBefore(to))) throw bad("Cursor fora do período pedido");

        TelemetryRequest r = new TelemetryRequest(devices, group, from, to, fields, every, fn, tz, cursor);
        if (!devices.isEmpty()) r.checkPoints(devices.size(), limits.maxPoints());
        return r;
    }

    public boolean aggregated() {
        return every != null;
    }

    // Windows of an aggregated answer times the number of devices must fit the limit
    public void checkPoints(int deviceCount, int maxPoints) {
        if (!aggregated()) return;
        long windows = Duration.between(alignedFrom(), alignedTo()).toMillis() / every.toMillis();
        if (windows * deviceCount > maxPoints) throw bad("Período grande demais para este every; use um every maior");
    }

    // Aggregated bounds snap to window edges (in tz for hour and day windows), so similar requests share a cache entry
    public Instant alignedFrom() {
        return aggregated() ? snap(from, false) : from;
    }

    public Instant alignedTo() {
        return aggregated() ? snap(to, true) : to;
    }

    private Instant snap(Instant t, boolean up) {
        long step = every.toMillis();
        if (tz == null) {
            long floor = Math.floorDiv(t.toEpochMilli(), step) * step;
            return Instant.ofEpochMilli(up && floor != t.toEpochMilli() ? floor + step : floor);
        }
        java.time.ZonedDateTime z = t.atZone(tz);
        if (every.equals(Duration.ofDays(1))) {
            // local midnights, whatever the day's length (DST days have 23 or 25 hours)
            java.time.ZonedDateTime start = z.toLocalDate().atStartOfDay(tz);
            return (up && !start.toInstant().equals(t) ? z.toLocalDate().plusDays(1).atStartOfDay(tz) : start).toInstant();
        }
        // sub-day windows on local wall-clock edges, as Flux places them with location
        long local = z.toLocalDateTime().toInstant(java.time.ZoneOffset.UTC).toEpochMilli();
        long floor = Math.floorDiv(local, step) * step;
        long snapped = up && floor != local ? floor + step : floor;
        return java.time.LocalDateTime.ofInstant(Instant.ofEpochMilli(snapped), java.time.ZoneOffset.UTC).atZone(tz).toInstant();
    }

    private static List<String> list(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        return Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private static Instant instant(String v, String name) {
        if (v == null) throw bad("Informe " + name + " (ISO-8601)");
        try {
            return Instant.parse(v);
        } catch (DateTimeException e) {
            try {
                return OffsetDateTime.parse(v).toInstant();
            } catch (DateTimeException e2) {
                throw bad("Data inválida em " + name + " (use ISO-8601)");
            }
        }
    }

    private static Duration every(String v) {
        Matcher m = EVERY.matcher(v);
        if (!m.matches()) throw bad("every inválido (ex.: 10s, 5m, 1h, 1d)");
        long n = Long.parseLong(m.group(1));
        Duration d = switch (m.group(2)) {
            case "s" -> Duration.ofSeconds(n);
            case "m" -> Duration.ofMinutes(n);
            case "h" -> Duration.ofHours(n);
            default -> Duration.ofDays(n);
        };
        if (d.compareTo(MIN_EVERY) < 0 || d.compareTo(MAX_EVERY) > 0) throw bad("every deve ficar entre 10s e 1d");
        return d;
    }

    private static ZoneId zone(String v) {
        if (!TZ.matcher(v).matches()) throw bad("tz inválido");
        try {
            ZoneId z = ZoneId.of(v);
            // region ids only (America/Sao_Paulo): Flux's timezone.location does not take fixed offsets
            boolean region = !(z instanceof java.time.ZoneOffset) && (z.getId().contains("/") || z.getId().equals("UTC"));
            if (!region) throw bad("tz deve ser uma região, ex.: America/Sao_Paulo");
            return z;
        } catch (DateTimeException e) {
            throw bad("tz inválido");
        }
    }

    private static IllegalArgumentException bad(String message) {
        return new IllegalArgumentException(message);
    }
}
