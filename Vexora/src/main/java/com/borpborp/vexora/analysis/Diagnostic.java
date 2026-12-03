package com.borpborp.vexora.analysis;

public record Diagnostic(int line, String message) {
    @Override
    public String toString() {
        return "[line " + line + "] " + message;
    }
}
