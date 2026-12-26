package com.parental.controller;

import android.content.Context;
import android.content.SharedPreferences;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;

public final class AppPrefs {
    private static final String PREFS = "parental_controller";
    private AppPrefs() {}

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String phone(Context c) {
        return prefs(c).getString("parent_phone", "");
    }

    static void setPhone(Context c, String number) {
        prefs(c).edit().putString("parent_phone", number.trim()).apply();
    }

    static Set<String> selected(Context c) {
        return new HashSet<>(prefs(c).getStringSet("selected_apps", new HashSet<String>()));
    }

    static void setSelected(Context c, Set<String> packages) {
        prefs(c).edit().putStringSet("selected_apps", new HashSet<>(packages)).apply();
    }

    static boolean enabled(Context c) {
        return prefs(c).getBoolean("monitor_enabled", false);
    }

    static void setEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean("monitor_enabled", enabled).apply();
    }

    // Configurable allowance, in minutes, before blocking starts. Default 5.
    static int allowanceMinutes(Context c) {
        return prefs(c).getInt("allowance_minutes", 5);
    }

    static void setAllowanceMinutes(Context c, int minutes) {
        prefs(c).edit().putInt("allowance_minutes", Math.max(1, minutes)).apply();
    }

    // Timestamp (millis) when monitoring was last started. Used so usage from
    // before monitoring was turned on this hour doesn't count toward the limit.
    static long monitorStartTime(Context c) {
        return prefs(c).getLong("monitor_start_time", 0L);
    }

    static void setMonitorStartTime(Context c, long time) {
        prefs(c).edit().putLong("monitor_start_time", time).apply();
    }

    // Hour-window tracking, shared between MonitorService's own polling loop and
    // the HourlyResetReceiver alarm, so both agree on the same state regardless
    // of which one notices an hour boundary first.
    static long currentHourStart(Context c) {
        return prefs(c).getLong("current_hour_start", 0L);
    }

    static void setCurrentHourStart(Context c, long value) {
        prefs(c).edit().putLong("current_hour_start", value).apply();
    }

    static long windowStart(Context c) {
        return prefs(c).getLong("window_start", 0L);
    }

    static void setWindowStart(Context c, long value) {
        prefs(c).edit().putLong("window_start", value).apply();
    }

    static boolean blocked(Context c) {
        return prefs(c).getBoolean("blocked", false);
    }

    static void setBlocked(Context c, boolean value) {
        prefs(c).edit().putBoolean("blocked", value).apply();
    }

    // Remembered screen position of the draggable floating lock icon.
    static int bubbleX(Context c) { return prefs(c).getInt("bubble_x", 0); }
    static int bubbleY(Context c) { return prefs(c).getInt("bubble_y", 300); }
    static void setBubblePosition(Context c, int x, int y) {
        prefs(c).edit().putInt("bubble_x", x).putInt("bubble_y", y).apply();
    }

    // App-lock PIN, stored only as a SHA-256 hash, never in plain text.
    static boolean hasPin(Context c) {
        return prefs(c).contains("pin_hash");
    }

    static void setPin(Context c, String pin) {
        prefs(c).edit().putString("pin_hash", hash(pin)).apply();
    }

    static void clearPin(Context c) {
        prefs(c).edit().remove("pin_hash").apply();
    }

    static boolean checkPin(Context c, String pin) {
        String stored = prefs(c).getString("pin_hash", null);
        return stored != null && stored.equals(hash(pin));
    }

    private static String hash(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(input.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : bytes) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(input.hashCode());
        }
    }
}
