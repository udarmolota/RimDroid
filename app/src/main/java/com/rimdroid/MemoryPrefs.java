package com.rimdroid;

import android.content.SharedPreferences;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * SharedPreferences that start empty and keep what is written only in memory: an instance's settings
 * during a safe start (game.SafeStart) read as a new instance's defaults, and nothing the launch code
 * writes on the way (an engine chosen once, a notice shown) reaches the player's real settings.
 */
final class MemoryPrefs implements SharedPreferences {
    private final Map<String, Object> values = new HashMap<>();

    @Override public Map<String, ?> getAll() { return new HashMap<>(values); }
    @Override public String getString(String key, String def) { Object v = values.get(key); return v instanceof String ? (String) v : def; }
    @SuppressWarnings("unchecked")
    @Override public Set<String> getStringSet(String key, Set<String> def) { Object v = values.get(key); return v instanceof Set ? (Set<String>) v : def; }
    @Override public int getInt(String key, int def) { Object v = values.get(key); return v instanceof Integer ? (Integer) v : def; }
    @Override public long getLong(String key, long def) { Object v = values.get(key); return v instanceof Long ? (Long) v : def; }
    @Override public float getFloat(String key, float def) { Object v = values.get(key); return v instanceof Float ? (Float) v : def; }
    @Override public boolean getBoolean(String key, boolean def) { Object v = values.get(key); return v instanceof Boolean ? (Boolean) v : def; }
    @Override public boolean contains(String key) { return values.containsKey(key); }
    @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
    @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }

    @Override public Editor edit() {
        return new Editor() {
            private final Map<String, Object> pending = new HashMap<>();
            private boolean clear;
            @Override public Editor putString(String k, String v) { pending.put(k, v); return this; }
            @Override public Editor putStringSet(String k, Set<String> v) { pending.put(k, v); return this; }
            @Override public Editor putInt(String k, int v) { pending.put(k, v); return this; }
            @Override public Editor putLong(String k, long v) { pending.put(k, v); return this; }
            @Override public Editor putFloat(String k, float v) { pending.put(k, v); return this; }
            @Override public Editor putBoolean(String k, boolean v) { pending.put(k, v); return this; }
            @Override public Editor remove(String k) { pending.put(k, null); return this; }
            @Override public Editor clear() { clear = true; return this; }
            @Override public boolean commit() { apply(); return true; }
            @Override public void apply() {
                if (clear) values.clear();
                for (Map.Entry<String, Object> e : pending.entrySet()) {
                    if (e.getValue() == null) values.remove(e.getKey());
                    else values.put(e.getKey(), e.getValue());
                }
            }
        };
    }
}
