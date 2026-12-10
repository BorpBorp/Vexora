package com.borpborp.vexora.analysis;

public final class Symbol {
    public enum Kind { LOCAL, PARAM, FUNCTION, EVENT_PARAM, GLOBAL, LOOP }

    private final String name;
    private final Kind kind;
    private final int line;
    private final boolean startsNull;
    private VType type;

    public Symbol(String name, VType type, Kind kind, int line) {
        this(name, type, kind, line, false);
    }

    public Symbol(String name, VType type, Kind kind, int line, boolean startsNull) {
        this.name = name;
        this.type = type;
        this.kind = kind;
        this.line = line;
        this.startsNull = startsNull;
    }

    public boolean startsNull() {
        return startsNull;
    }

    public String name() {
        return name;
    }

    public VType type() {
        return type;
    }

    public Kind kind() {
        return kind;
    }

    public int line() {
        return line;
    }

    void inferType(VType type) {
        this.type = type;
    }

    @Override
    public String toString() {
        return "Symbol[" + name + ": " + (type == null ? "?" : Types.describe(type)) + ", " + kind + ", line " + line + "]";
    }
}
