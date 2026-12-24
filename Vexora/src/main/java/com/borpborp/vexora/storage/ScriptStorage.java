package com.borpborp.vexora.storage;

public final class ScriptStorage {
    public void set(String key, int value)     { Storage.set(key, value); }
    public void set(String key, long value)    { Storage.set(key, value); }
    public void set(String key, double value)  { Storage.set(key, value); }
    public void set(String key, boolean value) { Storage.set(key, value); }
    public void set(String key, String value)  { Storage.set(key, value); }

    public int getInt(String key, int def)          { return Storage.get(key) instanceof Integer v ? v : def; }
    public long getLong(String key, long def)       { return Storage.get(key) instanceof Long v ? v : def; }
    public double getDouble(String key, double def) { return Storage.get(key) instanceof Double v ? v : def; }
    public boolean getBool(String key, boolean def) { return Storage.get(key) instanceof Boolean v ? v : def; }
    public String getString(String key, String def) { return Storage.get(key) instanceof String v ? v : def; }

    public boolean has(String key) { return Storage.has(key); }
    public void delete(String key) { Storage.delete(key); }
}