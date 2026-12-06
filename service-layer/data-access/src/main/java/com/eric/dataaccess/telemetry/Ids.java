package com.eric.dataaccess.telemetry;

import java.util.regex.Pattern;

// Whitelist for every id that reaches a Redis key or a Flux query
public final class Ids {

    private static final Pattern ID = Pattern.compile("[0-9A-Za-z-]{1,64}");

    private Ids() {}

    public static String check(String value, String name) {
        if (value == null || !ID.matcher(value).matches()) throw new IllegalArgumentException("Parâmetro inválido: " + name);
        return value;
    }
}
