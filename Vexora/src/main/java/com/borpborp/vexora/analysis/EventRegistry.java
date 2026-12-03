package com.borpborp.vexora.analysis;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.event.Event;

public final class EventRegistry {
    private static final List<String> PACKAGES = List.of(
        "org.bukkit.event.block",
        "org.bukkit.event.command",
        "org.bukkit.event.enchantment",
        "org.bukkit.event.entity",
        "org.bukkit.event.hanging",
        "org.bukkit.event.inventory",
        "org.bukkit.event.player",
        "org.bukkit.event.raid",
        "org.bukkit.event.server",
        "org.bukkit.event.vehicle",
        "org.bukkit.event.weather",
        "org.bukkit.event.world",
        "org.spigotmc.event.player",
        "io.papermc.paper.event.block",
        "io.papermc.paper.event.connection",
        "io.papermc.paper.event.connection.configuration",
        "io.papermc.paper.event.entity",
        "io.papermc.paper.event.inventory",
        "io.papermc.paper.event.packet",
        "io.papermc.paper.event.player",
        "io.papermc.paper.event.server",
        "io.papermc.paper.event.world",
        "io.papermc.paper.event.world.border",
        "com.destroystokyo.paper.event.block",
        "com.destroystokyo.paper.event.brigadier",
        "com.destroystokyo.paper.event.entity",
        "com.destroystokyo.paper.event.inventory",
        "com.destroystokyo.paper.event.player",
        "com.destroystokyo.paper.event.profile",
        "com.destroystokyo.paper.event.server"
    );

    private final ClassLoader loader;
    private final Map<String, Class<? extends Event>> cache = new ConcurrentHashMap<>();

    public EventRegistry() {
        this(EventRegistry.class.getClassLoader());
    }

    public EventRegistry(ClassLoader loader) {
        this.loader = loader;
    }

    public Optional<Class<? extends Event>> resolve(String scriptName) {
        Class<? extends Event> cached = cache.get(scriptName);
        if (cached != null) return Optional.of(cached);

        Optional<Class<? extends Event>> found = lookup(scriptName);
        found.ifPresent(cls -> cache.put(scriptName, cls));
        return found;
    }

    private Optional<Class<? extends Event>> lookup(String scriptName) {
        if (scriptName.isEmpty()) return Optional.empty();

        String simpleName = Character.toUpperCase(scriptName.charAt(0)) + scriptName.substring(1) + "Event";
        List<Class<? extends Event>> matches = new ArrayList<>();
        for (String pkg : PACKAGES) {
            Class<? extends Event> cls = load(pkg + "." + simpleName);
            if (cls != null && isListenable(cls)) matches.add(cls);
        }

        for (Class<? extends Event> cls : matches) {
            if (!cls.isAnnotationPresent(Deprecated.class)) return Optional.of(cls);
        }
        return matches.isEmpty() ? Optional.empty() : Optional.of(matches.getFirst());
    }

    private Class<? extends Event> load(String name) {
        try {
            Class<?> cls = Class.forName(name, false, loader);
            return Event.class.isAssignableFrom(cls) ? cls.asSubclass(Event.class) : null;
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    private static boolean isListenable(Class<?> cls) {
        for (Class<?> current = cls; current != null && current != Event.class; current = current.getSuperclass()) {
            try {
                Method handlers = current.getDeclaredMethod("getHandlerList");
                if (Modifier.isStatic(handlers.getModifiers())) return true;
            } catch (NoSuchMethodException ignored) {
            } catch (LinkageError e) {
                return false;
            }
        }
        return false;
    }
}
