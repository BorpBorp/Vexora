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
                Server.broadcast("Staff ${name} joined (${Server.onlinePlayers.size() + 1} online, staff check: ${isStaff("x")})")
            end
        }

        on blockBreak(event)
            blocksBroken = blocksBroken + 1
            if event.block.type is "DIAMOND_ORE" {
                event.cancelled = true
                event.player.sendMessage("Nope, ${blocksBroken} blocks broken so far")
            } else if blocksBroken >= 100 {
                Server.broadcast("${event.player.name} broke ${blocksBroken} blocks!")
            } else {
                return
            }
        end

        on playerQuit { Server.broadcast("someone left") }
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
        expectError("reassign Server", "Server = null\n", "can't be reassigned");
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
        expectError("Java call that may fire a handler", "local s: string? = \"a\"\non playerQuit { s = null }\nif s != null then\nServer.broadcast(\"x\")\nlocal n = s.length()\nend\n", "might be null");
        expectClean("handler-local null check survives Java calls", "on playerJoin(player) {\nlocal t: string? = null\nt = player.name\nif t != null {\nplayer.sendMessage(t)\nplayer.sendMessage(t)\n}\n}\n");
        expectError("misspelled enum name in a comparison", "on blockBreak(event) {\nif event.block.type is \"DIAMOND_OR\" { event.cancelled = true }\n}\n", "has no constant 'DIAMOND_OR'");
        expectClean("while loop, both styles", "local i = 0\nwhile i < 10 do\ni = i + 1\nend\nwhile i > 0 {\ni = i - 1\n}\n");
        expectClean("for loops with step, break and continue", "local total = 0\nfor i = 1, 10 do\nif i == 3 then continue end\nif i == 8 then break end\ntotal = total + i\nend\nfor j = 10, 1, -2 { total = total + j }\nfor d = 0.0, 1.0, 0.25 do\nlocal half = d / 2\nend\n");
        expectError("break outside a loop", "break\n", "only be used inside a while or for loop");
        expectError("continue inside a delay inside a loop", "on playerJoin(p) {\nwhile true do\ndelay(50) { continue }\nend\n}\n", "only be used inside a while or for loop");
        expectError("break inside a function inside a loop", "while true do\nfunction f() { break }\nend\n", "only be used inside a while or for loop");
        expectError("loop variable is read-only", "for i = 1, 3 do\ni = 5\nend\n", "Loop variable 'i' can't be changed");
        expectError("zero loop step", "for i = 1, 3, 0 do\nend\n", "can't be 0");
        expectError("non-numeric loop bound", "for i = 1, \"x\" do\nend\n", "needs a number");
        expectError("while condition must be bool", "while 1 do\nend\n", "must be a bool");
        expectError("null check doesn't survive a loop that clears it", "local s: string? = \"a\"\nwhile true do\nlocal n = s.length()\ns = null\nend\n", "might be null");
        expectError("value assigned in a loop might be missing after it", "local x\nwhile false do\nx = 5\nend\nlocal y = x + 1\n", "might be null");
        expectClean("while null check narrows the body", "local s: string? = \"a\"\nwhile s != null do\nlocal n = s.length()\ns = null\nend\n");
        expectClean("while == null narrows after the loop", "local s: string? = null\nwhile s == null do\ns = \"x\"\nend\nlocal n = s.length()\n");
        expectError("break skips the after-loop narrowing", "local s: string? = null\nwhile s == null do\nbreak\nend\nlocal n = s.length()\n", "might be null");
        expectClean("loop variable captured by a delay", "on playerJoin(player) {\nfor i = 1, 3 do\ndelay(i * 1000) { player.sendMessage(\"${i}\") }\nend\n}\n");
        expectClean("Java class types on params, returns and locals", "function heal(Player p, double amount) {\np.health = amount\n}\nfunction spot(Entity e): Location {\nreturn e.location\n}\non playerJoin(player) {\nheal(player, 20.0)\nlocal where: Location = spot(player)\nlocal target: Player?\nif target != null { target.sendMessage(\"hi\") }\nlocal block: Block = where.block\nlocal kind: Material = block.type\n}\n");
        expectError("unknown class type", "local p: Playr? = null\n", "Unknown type 'Playr'");
        expectError("wrong Java type assigned", "on blockBreak(event) {\nlocal p: Player = event.block\n}\n", "Can't put Block into 'p', which is Player");
        expectError("Java-typed local starts null", "local p: Player\non playerJoin(player) {\np.sendMessage(\"x\")\n}\n", "might be null");
        expectClean("subclass passed where a parent type is wanted", "function f(LivingEntity e) {\n}\non playerJoin(player) {\nf(player)\n}\n");
        expectError("parent passed where a subclass is wanted", "function f(Player p) {\n}\non entityDamage(event) {\nf(event.entity)\n}\n", "must be Player, not Entity");
        expectClean("string into a Component local", "local c: Component = \"<red>hi\"\n");
        expectError("Component can't be compared with a string", "function f(Component c): bool { return c == \"x\" }\n", "Can't compare Component with string");
        expectClean("long type and literals", "local big: long = 3000000000L\nlocal small: long = 5\nlocal min = -9223372036854775808L\nfunction twice(long n): long { return n * 2 }\nlocal t = twice(big)\n");
        expectError("long literal too big", "local x = 9223372036854775808L\n", "doesn't fit in a long");
        expectError("big int literal suggests L", "local x = 3000000000\n", "add L to make it a long");
        expectError("long into int", "local x: int = 5L\n", "Can't put long into 'x', which is int");
        expectClean("lists: literals, methods and for-in", "local gens: list<Location> = []\nlocal nums = [1, 2, 3]\nlocal wide: list<double> = [1, 2.5]\nnums.add(4)\nlocal has = nums.contains(2)\nlocal first = nums.get(0) + 1\nnums.set(0, 9)\nlocal n = nums.size + nums.size()\nfor x in nums do\nlocal y = x * 2\nend\nfunction total(list<int> values): int {\nlocal t = 0\nfor v in values { t = t + v }\nreturn t\n}\nlocal sum = total([1, 2])\nlocal nested: list<list<string>> = [[\"a\"], []]\n");
        expectError("empty list needs a type", "local x = []\n", "Can't tell the item type of an empty list");
        expectError("mixed list items", "local x = [1, \"a\"]\n", "must all be the same type");
        expectError("wrong item added", "local x = [1]\nx.add(\"a\")\n", "Can't put string into a list<int>");
        expectError("lists are not interchangeable", "local a = [1]\nlocal b: list<long> = a\n", "Can't put list<int> into 'b', which is list<long>");
        expectError("list index must be int", "local a = [1]\nlocal b = a.get(1L)\n", "index for 'get' must be an int");
        expectError("unknown list method", "local a = [1]\na.push(2)\n", "has no method 'push'");
        expectError("nullable list needs a check", "local a: list<int>?\nfor x in a do\nend\n", "might be null");
        expectError("loop over a non-list", "for x in 5 do\nend\n", "Can only loop over a list");
        expectError("list of nullable numbers", "local a: list<int?> = []\n", "Lists can't hold int?");
        expectError("for-in variable is read-only", "for x in [1] do\nx = 2\nend\n", "Loop variable 'x' can't be changed");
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
