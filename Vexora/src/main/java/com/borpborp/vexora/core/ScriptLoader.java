package com.borpborp.vexora.core;

public final class ScriptLoader extends ClassLoader {
    public ScriptLoader(ClassLoader parent) { super(parent); }

    public Class<?> define(String name, byte[] bytes) {
        return defineClass(name, bytes, 0, bytes.length);
    }
}