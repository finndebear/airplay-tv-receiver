package com.airplay.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import java.nio.charset.StandardCharsets;

final class ReceiverSettings {
    private ReceiverSettings() {}
    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("receiver", Context.MODE_PRIVATE);
    }

    // Upgrades may contain legacy address-based entries. Keep verified sender keys only.
    static void cleanTrustedSenders(Context context) {
        SharedPreferences settings = prefs(context);
        java.util.Set<String> keys = new java.util.HashSet<>(
                settings.getStringSet("trusted", java.util.Collections.emptySet()));
        if (keys.removeIf(id -> !isSenderKey(id))) settings.edit().putStringSet("trusted", keys).apply();
    }

    static boolean isSenderKey(String id) {
        return id != null && id.matches("[a-fA-F0-9]{64}");
    }

    static boolean stopped(Context context) {
        return prefs(context).getBoolean("stopped", false);
    }

    static boolean canReceive(Context context) {
        return Build.VERSION.SDK_INT < 37 || context.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK")
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    // The RAOP label also contains twelve hexadecimal digits and an @.
    static String name(String raw) {
        String value = raw.replaceAll("[\\p{Cntrl}]", "").trim();
        if (value.getBytes(StandardCharsets.UTF_8).length <= 50) return value;
        int n = 0, bytes = 0;
        while (n < value.length()) {
            int cp = value.codePointAt(n);
            bytes += cp <= 127 ? 1 : cp <= 2047 ? 2 : cp <= 65535 ? 3 : 4;
            if (bytes > 50) break;
            n += Character.charCount(cp);
        }
        return value.substring(0, n).trim();
    }

    static int delay(String raw) {
        try { return Math.max(-500, Math.min(500, Integer.parseInt(raw.trim()))); }
        catch (NumberFormatException invalid) { return 0; }
    }
}
