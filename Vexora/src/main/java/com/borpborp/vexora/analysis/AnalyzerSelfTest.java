package com.borpborp.vexora.analysis;

import java.util.logging.Logger;

import com.borpborp.vexora.core.AST;
import com.borpborp.vexora.core.Lexer;
import com.borpborp.vexora.core.Parser;

public final class AnalyzerSelfTest {
    private static final String SAMPLE = """
        local blocksBroken: int = 0

        function isStaff(string? name): bool {
            return name is "Notch" or name is "jeb_"
        }

        function welcome(string name): string
            return "Welcome to the server, ${name}!"
        end

        on playerJoin(event) {
            local name: string = event.player.name
            event.player.sendMessage(welcome(name))
            if isStaff(name) then
                server.broadcast("Staff ${name} joined (${server.onlinePlayers.size() + 1} online, staff check: ${isStaff("x")})")
            end
        }

        on blockBreak(event)
            blocksBroken = blocksBroken + 1
            if event.block.type is "DIAMOND_ORE" {
                event.cancelled = true
                event.player.sendMessage("Nope, ${blocksBroken} blocks broken so far")
            } else if blocksBroken >= 100 {
                server.broadcast("${event.player.name} broke ${blocksBroken} blocks!")
            } else {
                return
            }
        end

        on playerQuit { server.broadcast("someone left") }
        """;

    private final Logger logger;
    private final EventRegistry events = new EventRegistry();
    private final JavaInterop interop = new JavaInterop();
    private int passed;
    private int failed;

    public AnalyzerSelfTest(Logger logger) {
        this.logger = logger;
    }

    public boolean run() {
        logger.info("=== analyzer self-test ===");

        expectClean("sample script", SAMPLE);
        expectClean("inferred local and return", "function add(int a, int b) { return a + b }\nlocal x = add(1, 2)\nlocal y: double = x\n");
        expectClean("widening int to double", "local d: double = 5\n");
        expectClean("null narrowing in if", "function f(string? s): int {\n if s != null then\n return s.length()\n end\n return 0\n}\n");
        expectClean("early return narrowing", "function f(string? s): int {\n if s == null { return 0 }\n return s.length()\n}\n");
        expectClean("and narrowing", "function f(string? s): bool { return s != null and s.length() > 3 }\n");
        expectClean("nested function sees outer local", "function outer(): int {\n local base = 10\n function inner(int n): int { return base + n }\n return inner(5)\n}\n");
        expectClean("call before declaration", "local v = later()\nfunction later(): int { return 1 }\n");
        expectClean("untyped local typed by first assignment", "local x\nx = 5\nlocal y: int = x\n");
        expectClean("typed local without value then assigned", "local c: int\nc = 3\nlocal d = c + 1\n");
        expectClean("assigned in both branches", "local c: int\nif true then\nc = 1\nelse\nc = 2\nend\nlocal d = c + 1\n");
        expectClean("param named player gets the Player", "on playerJoin(player) { player.sendMessage(\"Welcome ${player.name}\") }\n");
        expectClean("capitalized event name", "on PlayerJoin(player) { player.sendMessage(\"hi\") }\n");
        expectClean("param named block gets the Block", "on blockBreak(block) { local t = block.type }\n");
        expectClean("other param names get the event", "on blockBreak(e) { e.cancelled = true }\n");
        expectClean("typed param by name", "on PlayerJoin(player: Player) { player.sendMessage(\"hi\") }\n");
        expectClean("typed param by type", "on playerJoin(p: Player) { p.sendMessage(\"hi\") }\n");
        expectClean("typed param is the event", "on blockBreak(e: BlockBreakEvent) { e.cancelled = true }\n");
        expectClean("typed param by supertype", "on blockBreak(b: Block) { local t = b.type }\n");
        expectClean("unassigned local checked for null", "local c: int\nif c != null then\nlocal d = c + 1\nend\n");

        expectError("narrowing int", "local i: int = 1.5\n", "Can't put double into 'i'");
        expectError("string plus", "local s = \"a\" + \"b\"\n", "'+' only works on numbers");
        expectError("unknown variable", "local x = y\n", "Unknown variable 'y'");
        expectError("nullable member", "function f(string? s): int { return s.length() }\n", "might be null");
        expectError("null into non-null", "local s: string = null\n", "Can't put null into 's'");
        expectError("player param is not the event", "on blockBreak(player) { player.cancelled = true }\n", "Player has no settable property 'cancelled'");
        expectError("typed param missing", "on playerJoin(b: Block) { return }\n", "PlayerJoinEvent has no Block");
        expectError("typed param name mismatch", "on playerJoin(player: Block) { return }\n", "is Player, not Block");
        expectError("typed param ambiguous", "on playerTeleport(loc: Location) { return }\n", "has more than one Location");
        expectError("read untyped before value", "local x\nlocal y = x\n", "used before it's given a value");
        expectError("typed local read while null", "local c: int\nlocal d = c + 1\n", "might be null");
        expectError("assigned in one branch only", "local c: int\nif true then\nc = 1\nend\nlocal d = c + 1\n", "might be null");
        expectError("first assignment fixes type", "local x\nx = 5\nx = \"a\"\n", "Can't put string into 'x', which is int");
        expectError("first assignment is null", "local x\nx = null\n", "Can't tell the type");
        expectError("untyped null", "local x = null\n", "Can't tell the type");
        expectError("missing return path", "function f(bool b): int {\n if b then\n return 1\n end\n}\n", "must return an int on every path");
        expectError("wrong arg type", "function f(int n) { return }\nf(\"hi\")\n", "must be int, not string");
        expectError("wrong arg count", "function f(int n) { return }\nf()\n", "takes 1 argument(s) but got 0");
        expectError("unknown event", "on fooBar(e) { return }\n", "Unknown event 'fooBar'");
        expectError("unknown property", "on playerJoin(e) { local x = e.player.flyingSpeedz }\n", "has no property 'flyingSpeedz'");
        expectError("bad method args", "on playerJoin(e) { e.player.sendMessage(1, 2, 3) }\n", "has no method 'sendMessage'");
        expectError("if condition type", "if 5 then\nlocal a = 1\nend\n", "must be a bool, not int");
        expectError("handler returns value", "on playerJoin(e) { return 5 }\n", "can't return a value");
        expectError("top-level return", "return\n", "'return' can only be used");
        expectError("redeclare", "local a = 1\nlocal a = 2\n", "already declared");
        expectError("void used as value", "function f() { return }\nlocal x = f()\n", "doesn't return a value");
        expectError("recursion needs type", "function f(int n) { return f(n) }\n", "calls itself");
        expectError("mixed returns", "function f(bool b) {\n if b then\n return 1\n end\n return \"x\"\n}\n", "returns both int and string");
        expectError("compare never null", "local i = 1\nlocal b = i == null\n", "can never be null");
        expectError("reassign server", "server = null\n", "can't be reassigned");
        expectError("int overflow", "local x = 99999999999\n", "doesn't fit in an int");
        expectClean("delay uses event param", "on playerJoin(player) { delay(1000) { player.sendMessage(\"hi\") } }\n");
        expectError("delay needs whole number", "delay(1.5) { return }\n", "whole number");
        expectError("delay can't return value", "delay(10) { return 5 }\n", "can't return a value");
        expectError("delay can't change captured local", "on playerJoin(p) {\nlocal n = 1\ndelay(10) { n = 2 }\n}\n", "it's a copy");

        logger.info("--- edge cases ---");
        expectClean("smallest int", "local x = -2147483648\n");
        expectError("divide whole number by zero", "local x = 5 / 0\n", "by 0");
        expectClean("divide decimal by zero is allowed", "local x = 5.0 / 0\n");
        expectError("very long expression", "local x = 1" + " + 1".repeat(20000) + "\n", "nested too deeply");
        expectError("very long condition", "local b = true\nif b" + " and b".repeat(20000) + " then\nlocal y = 1\nend\n", "nested too deeply");
        expectError("many 'not's", "local x = " + "not ".repeat(1000) + "true\n", "nested too deeply");
        expectError("long chain of inferred functions", inferredChain(5000), "Too many functions depend");
        expectError("mutual recursion", "function a() { return b() }\nfunction b() { return a() }\n", "calls itself");
        expectError("wait() is blocked", "on playerJoin(p) { p.wait() }\n", "has no method 'wait'");
        expectError("getClass is blocked", "on playerJoin(p) { local c = p.class }\n", "has no property 'class'");
        expectClean("null check on a nullable variable that is set", "local s: string? = \"a\"\nif s != null then\nlocal n = s.length()\nend\n");
        expectClean("null check holds in plain top-level code", "local s: string? = \"a\"\nlocal n = s.length()\n");
        expectError("functions don't trust outer null checks", "local s: string? = \"a\"\nfunction f(): int { return s.length() }\n", "might be null");
        expectError("handlers see default-null locals as nullable", "local c: int\nc = 0\non playerJoin(p) { c = c + 1 }\n", "might be null");
        expectError("call that may set a variable to null", "local s: string? = \"a\"\nfunction clear() { s = null }\nif s != null then\nclear()\nlocal n = s.length()\nend\n", "might be null");
        expectError("Java call that may fire a handler", "local s: string? = \"a\"\non playerQuit { s = null }\nif s != null then\nserver.broadcast(\"x\")\nlocal n = s.length()\nend\n", "might be null");
        expectClean("handler-local null check survives Java calls", "on playerJoin(player) {\nlocal t: string? = null\nt = player.name\nif t != null {\nplayer.sendMessage(t)\nplayer.sendMessage(t)\n}\n}\n");
        expectReuseRejected();
        expectExposedTypes();

        String summary = passed + " passed, " + failed + " failed";
        if (failed == 0) logger.info("=== self-test done: " + summary + " ===");
        else logger.warning("=== self-test done: " + summary + " ===");
        return failed == 0;
    }

    private void expectClean(String label, String source) {
        AnalyzedScript result = analyze(label, source);
        if (result == null) return;
        if (!result.hasErrors()) {
            pass(label);
        } else {
            fail(label, "expected no errors, got " + result.diagnostics());
        }
    }

    private void expectError(String label, String source, String expected) {
        AnalyzedScript result = analyze(label, source);
        if (result == null) return;
        boolean found = result.diagnostics().stream().anyMatch(d -> d.message().contains(expected));
        if (found) {
            pass(label + " -> " + result.diagnostics().getFirst());
        } else {
            fail(label, "expected an error containing \"" + expected + "\", got " + result.diagnostics());
        }
    }

    private AnalyzedScript analyze(String label, String source) {
        try {
            AST.Script script = new Parser(label, new Lexer(source).tokenize()).parseScript();
            return new Analyzer(events, interop).analyze(script);
        } catch (RuntimeException | StackOverflowError e) {
            fail(label, "crashed: " + e);
            return null;
        }
    }

    private void expectReuseRejected() {
        Analyzer analyzer = new Analyzer(events, interop);
        AST.Script script = new Parser("reuse", new Lexer("local x = 1\n").tokenize()).parseScript();
        analyzer.analyze(script);
        try {
            analyzer.analyze(script);
            fail("analyzer reuse", "a second analyze() call was allowed");
        } catch (IllegalStateException e) {
            pass("analyzer reuse is rejected");
        }
    }

    private void expectExposedTypes() {
        String label = "function types and local symbols are exposed";
        AnalyzedScript result = analyze(label, "function add(int a, int b) { return a + b }\nlocal x = add(1, 2)\nlocal y: string?\n");
        if (result == null) return;

        AST.FunctionDeclaration add = result.script().functions().getFirst();
        VType.FunctionType addType = result.functionTypes().get(add);
        Symbol x = result.declarations().get(result.script().topLevel().get(0));
        Symbol y = result.declarations().get(result.script().topLevel().get(1));

        boolean ok = addType != null && addType.returnType() == VType.Prim.INT
            && addType.params().equals(java.util.List.of(VType.Prim.INT, VType.Prim.INT))
            && x != null && x.type() == VType.Prim.INT
            && y != null && y.type().equals(new VType.Nullable(VType.Prim.STRING));
        if (ok) pass(label);
        else fail(label, "add=" + addType + ", x=" + x + ", y=" + y);
    }

    private static String inferredChain(int length) {
        StringBuilder source = new StringBuilder();
        for (int i = 0; i < length; i++) {
            source.append("function f").append(i).append("() { return f").append(i + 1).append("() }\n");
        }
        return source.append("function f").append(length).append("() { return 1 }\n").toString();
    }

    private void pass(String message) {
        passed++;
        logger.info("PASS " + message);
    }

    private void fail(String label, String reason) {
        failed++;
        logger.warning("FAIL " + label + ": " + reason);
    }
}
