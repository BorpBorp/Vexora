package com.borpborp.vexora.core;

public final class LoopGuard {
    public static final long WINDOW_MS = 50;
    public static final int MAX_CHECKS = 1000;

    private static final ThreadLocal<long[]> STATE = ThreadLocal.withInitial(() -> new long[2]);

    private LoopGuard() {}

    public static void prepare() {
        STATE.get()[1] = 0;
    }

    public static void check(String script, int line) {
        long[] state = STATE.get();
        long now = System.currentTimeMillis();

        if (now - state[0] > WINDOW_MS) {
            state[0] = now;
            state[1] = 0;
        }

        if (++state[1] > MAX_CHECKS) {
            state[1] = 0;
            throw new IllegalStateException("Script '" + script + "' line " + line + ": infinite loop detected");
        }
    }
}
