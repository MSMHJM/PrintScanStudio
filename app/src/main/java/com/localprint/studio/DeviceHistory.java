package com.localprint.studio;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** The locally saved devices, in most-recently-connected order. */
final class DeviceHistory {
    private static final String HISTORY_KEY = "deviceHistoryV1";
    private static final int LIMIT = 8;

    private final SharedPreferences preferences;

    DeviceHistory(SharedPreferences preferences) {
        this.preferences = preferences;
    }

    synchronized List<DeviceTarget> load() {
        if (!preferences.contains(HISTORY_KEY)) {
            List<DeviceTarget> records = new ArrayList<>();
            DeviceTarget legacy = legacyTarget("deviceAddress");
            if (legacy == null) legacy = legacyTarget("scanner");
            if (legacy != null) records.add(legacy);
            // Write an empty history too, so stale legacy settings cannot reappear later.
            save(records);
            return records;
        }

        List<DeviceTarget> records = new ArrayList<>();
        String stored = preferenceString(HISTORY_KEY);
        if (stored == null) return records;
        try {
            JSONArray array = new JSONArray(stored);
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < array.length() && records.size() < LIMIT; i++) {
                JSONObject record = array.optJSONObject(i);
                if (record == null) continue;
                String host = field(record, "host");
                String key = hostKey(host);
                if (key == null || !seen.add(key)) continue;
                String name = field(record, "name");
                records.add(new DeviceTarget(name == null ? host : name, host,
                        endpoint(field(record, "ipp"), true), endpoint(field(record, "scan"), false)));
            }
        } catch (JSONException ignored) {
            // A corrupt history behaves like an empty, already initialized history.
        }
        return records;
    }

    synchronized void remember(DeviceTarget target) {
        String key = hostKey(target.host);
        if (key == null) return;
        List<DeviceTarget> records = load();
        String name = nonBlank(target.name);
        String ipp = endpoint(target.ippEndpoint, true);
        String scan = endpoint(target.scanEndpoint, false);
        for (int i = 0; i < records.size(); i++) {
            DeviceTarget previous = records.get(i);
            if (key.equals(hostKey(previous.host))) {
                if (name == null) name = previous.name;
                if (ipp == null) ipp = previous.ippEndpoint;
                if (scan == null) scan = previous.scanEndpoint;
                records.remove(i);
                break;
            }
        }
        records.add(0, new DeviceTarget(name == null ? target.host : name, target.host.trim(), ipp, scan));
        save(records);
    }

    synchronized void forget(DeviceTarget target) {
        String key = hostKey(target.host);
        if (key == null) return;
        List<DeviceTarget> records = load();
        if (records.removeIf(record -> key.equals(hostKey(record.host)))) save(records);
    }

    private void save(List<DeviceTarget> records) {
        JSONArray array = new JSONArray();
        for (int i = 0; i < records.size() && i < LIMIT; i++) {
            DeviceTarget target = records.get(i);
            try {
                JSONObject record = new JSONObject();
                record.put("name", target.name);
                record.put("host", target.host);
                record.put("ipp", target.ippEndpoint);
                record.put("scan", target.scanEndpoint);
                array.put(record);
            } catch (JSONException impossible) {
                // The keys are constant, and all values are strings or null.
                throw new AssertionError(impossible);
            }
        }
        preferences.edit().putString(HISTORY_KEY, array.toString()).apply();
    }

    private DeviceTarget legacyTarget(String key) {
        String value = preferenceString(key);
        if (value == null) return null;
        try {
            return DeviceTarget.manual(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private String preferenceString(String key) {
        try {
            return preferences.getString(key, null);
        } catch (ClassCastException ignored) {
            return null;
        }
    }

    private static String field(JSONObject record, String key) {
        Object value = record.opt(key);
        return value instanceof String ? nonBlank((String) value) : null;
    }

    private static String nonBlank(String value) {
        return value == null || value.trim().isEmpty() ? null : value;
    }

    private static String hostKey(String value) {
        if (nonBlank(value) == null) return null;
        String host = value.trim();
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        String authority = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        try {
            URI check = new URI("http://" + authority);
            if (check.getHost() == null || !authority.equals(check.getRawAuthority())
                    || check.getRawUserInfo() != null || check.getPort() != -1 || authority.endsWith(":")) {
                return null;
            }
        } catch (URISyntaxException ignored) {
            return null;
        }
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        return host.toLowerCase(Locale.ROOT);
    }

    private static String endpoint(String value, boolean print) {
        if (nonBlank(value) == null) return null;
        try {
            boolean absolute = value.contains("://");
            URI uri = new URI(absolute ? value : "http://" + value);
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            if (!("http".equals(scheme) || "https".equals(scheme)
                    || print && ("ipp".equals(scheme) || "ipps".equals(scheme)))) return null;
            if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || uri.getPort() == 0 || uri.getPort() > 65_535) return null;
            return value;
        } catch (URISyntaxException ignored) {
            return null;
        }
    }
}
