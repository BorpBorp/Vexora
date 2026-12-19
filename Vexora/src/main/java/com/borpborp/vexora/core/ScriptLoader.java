package com.borpborp.vexora.core;

import java.util.HashMap;
import java.util.Map;

public final class ScriptLoader extends ClassLoader {
    private final Map<String, byte[]> pending = new HashMap<>();

    public ScriptLoader(ClassLoader parent) { super(parent); }

    public void add(String name, byte[] bytes) { pending.put(name, bytes); }

    public Class<?> define(String name, byte[] bytes) {
        return defineClass(name, bytes, 0, bytes.length);
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        byte[] bytes = pending.get(name);
        if (bytes == null) throw new ClassNotFoundException(name);
        return defineClass(name, bytes, 0, bytes.length);
    }
}