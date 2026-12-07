package com.eric.dataaccess.live;

import java.util.regex.Pattern;

// Redis stream ids are "<ms>-<seq>"; compared numerically, never as text
public final class StreamIds {

    private static final Pattern ID = Pattern.compile("\\d{1,19}-\\d{1,19}");

    private StreamIds() {}

    public static boolean valid(String id) {
        if (id == null || !ID.matcher(id).matches()) return false;
        try {
            String[] p = id.split("-");
            Long.parseLong(p[0]);
            Long.parseLong(p[1]);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public static int compare(String a, String b) {
        String[] x = a.split("-");
        String[] y = b.split("-");
        int c = Long.compare(Long.parseLong(x[0]), Long.parseLong(y[0]));
        return c != 0 ? c : Long.compare(Long.parseLong(x[1]), Long.parseLong(y[1]));
    }
}
