package com.borpborp.vexora.analysis;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public final class TypeRegistry {
    private static final List<String> PACKAGES = List.of(
        "org.bukkit",
        "org.bukkit.entity",
        "org.bukkit.block",
        "org.bukkit.block.data",
        "org.bukkit.inventory",
        "org.bukkit.inventory.meta",
        "org.bukkit.util",
        "org.bukkit.potion",
        "org.bukkit.scoreboard",
        "org.bukkit.attribute",
        "org.bukkit.enchantments",
        "org.bukkit.boss",
        "org.bukkit.command",
        "net.kyori.adventure.text",
        "net.kyori.adventure.text.format"
    );

    private final ClassLoader loader;
    private final Map<String, Class<?>> cache = new ConcurrentHashMap<>();

    public TypeRegistry() {
        this(TypeRegistry.class.getClassLoader());
    }

    public TypeRegistry(ClassLoader loader) {
        this.loader = loader;
    }

    public Optional<Class<?>> resolve(String simpleName) {
        Class<?> cached = cache.get(simpleName);
        if (cached != null) return Optional.of(cached);
        if (simpleName.isEmpty() || !Character.isUpperCase(simpleName.charAt(0))) return Optional.empty();

        for (String pkg : PACKAGES) {
            Class<?> cls = load(pkg + "." + simpleName);
            if (cls != null) {
                cache.put(simpleName, cls);
                return Optional.of(cls);
            }
        }
        return Optional.empty();
    }

    private Class<?> load(String name) {
        try {
            Class<?> cls = Class.forName(name, false, loader);
            return Modifier.isPublic(cls.getModifiers()) && !cls.isAnnotation() ? cls : null;
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }
}
