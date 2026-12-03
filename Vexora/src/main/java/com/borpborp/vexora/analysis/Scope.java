package com.borpborp.vexora.analysis;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

public final class Scope {
    private final Scope parent;
    private final boolean boundary;
    private final Map<String, Symbol> symbols = new HashMap<>();
    private final Map<Symbol, VType> narrowed = new IdentityHashMap<>();

    public Scope(Scope parent) {
        this(parent, false);
    }

    public Scope(Scope parent, boolean boundary) {
        this.parent = parent;
        this.boundary = boundary;
    }

    public Scope parent() {
        return parent;
    }

    public Symbol lookup(String name) {
        for (Scope scope = this; scope != null; scope = scope.parent) {
            Symbol symbol = scope.symbols.get(name);
            if (symbol != null) return symbol;
        }
        return null;
    }

    public boolean declare(Symbol symbol) {
        return symbols.putIfAbsent(symbol.name(), symbol) == null;
    }

    public boolean canSee(Symbol symbol) {
        for (Scope scope = this; scope != null; scope = scope.parent) {
            if (scope.symbols.get(symbol.name()) == symbol) return true;
        }
        return false;
    }

    public VType typeOf(Symbol symbol) {
        for (Scope scope = this; scope != null; scope = scope.parent) {
            VType type = scope.narrowed.get(symbol);
            if (type != null) return type;
            if (scope.boundary) break;
        }
        return outsideType(symbol);
    }

    public static VType outsideType(Symbol symbol) {
        VType type = symbol.type();
        if (type == null) return null;
        return symbol.startsNull() ? Types.makeNullable(type) : type;
    }

    public void narrow(Symbol symbol, VType type) {
        narrowed.put(symbol, type);
    }

    public Set<Symbol> ownNarrowed() {
        Set<Symbol> result = Collections.newSetFromMap(new IdentityHashMap<>());
        result.addAll(narrowed.keySet());
        return result;
    }

    public Set<Symbol> narrowedInView() {
        Set<Symbol> result = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Scope scope = this; scope != null; scope = scope.parent) {
            result.addAll(scope.narrowed.keySet());
            if (scope.boundary) break;
        }
        return result;
    }
}
