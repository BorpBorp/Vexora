package com.borpborp.vexora.storage;

import java.io.File;
import java.sql.*;
import java.util.Map;
import java.util.concurrent.*;
import java.util.logging.Logger;

public final class Storage {
    private static Connection conn;
    private static ExecutorService writer;
    private static Logger log;

    private static final Map<String, Object> cache = new ConcurrentHashMap<>();

    private Storage() {}

    public static void init(File dataFolder, Logger logger) throws SQLException {
        log = logger;
        dataFolder.mkdirs();
        conn = DriverManager.getConnection("jdbc:sqlite:" + new File(dataFolder, "storage.db").getPath());
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("""
                CREATE TABLE IF NOT EXISTS vexora_storage (
                    key   TEXT PRIMARY KEY,
                    type  TEXT NOT NULL,
                    value TEXT NOT NULL
                )""");
            try (ResultSet rs = st.executeQuery("SELECT key, type, value FROM vexora_storage")) {
                while (rs.next()) cache.put(rs.getString(1), decode(rs.getString(2), rs.getString(3)));
            }
        }
        writer = Executors.newSingleThreadExecutor(r -> new Thread(r, "Vexora-Storage"));
    }

    public static void shutdown() {
        if (writer == null) return;
        writer.shutdown();
        try {
            writer.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {}
        try {
            conn.close();
        } catch (SQLException ignored) {}
    }

    public static Object get(String key) {
        return cache.get(key);
    }

    public static boolean has(String key) {
        return cache.containsKey(key);
    }

    public static void set(String key, Object value) {
        if (value == null) {
            delete(key);
            return;
        }
        String type = typeOf(value);
        String encoded = value.toString();
        cache.put(key, value);
        async(() -> {
            try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO vexora_storage (key, type, value) VALUES (?, ?, ?) " +
                "ON CONFLICT(key) DO UPDATE SET type = excluded.type, value = excluded.value")) {
                ps.setString(1, key);
                ps.setString(2, type);
                ps.setString(3, encoded);
                ps.executeUpdate();
            }
        });
    }

    public static void delete(String key) {
        cache.remove(key);
        async(() -> {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM vexora_storage WHERE key = ?")) {
                ps.setString(1, key);
                ps.executeUpdate();
            }
        });
    }

    private interface SqlTask {
        void run() throws SQLException;
    }

    private static void async(SqlTask task) {
        writer.execute(() -> {
            try {
                task.run();
            } catch (SQLException e) {
                log.warning("[Vexora] storage write failed: " + e.getMessage());
            }
        });
    }

    private static String typeOf(Object v) {
        if (v instanceof Integer) return "int";
        if (v instanceof Long) return "long";
        if (v instanceof Double) return "double";
        if (v instanceof Float) return "float";
        if (v instanceof Boolean) return "bool";
        if (v instanceof String) return "string";
        throw new IllegalArgumentException("Can't store value of type " + v.getClass().getSimpleName());
    }

    private static Object decode(String type, String v) {
        return switch (type) {
            case "int" -> Integer.parseInt(v);
            case "long" -> Long.parseLong(v);
            case "double" -> Double.parseDouble(v);
            case "float" -> Float.parseFloat(v);
            case "bool" -> Boolean.parseBoolean(v);
            default -> v;
        };
    }
}