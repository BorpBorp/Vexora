package com.borpborp.vexora.analysis;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.block.BlockType;
import org.bukkit.inventory.ItemType;
import org.bukkit.persistence.PersistentDataType;

import com.borpborp.vexora.core.AST;
import com.borpborp.vexora.core.AST.HandlerParameter;
import com.borpborp.vexora.core.Lexer.TokenType;
import com.borpborp.vexora.storage.ScriptStorage;

public final class Analyzer {
    private enum ContextKind { TOP_LEVEL, FUNCTION, HANDLER, DELAY }

    private enum CheckState { UNCHECKED, CHECKING, DONE }

    private record ReturnSite(VType type, int line) {}

    private record Context(ContextKind kind, String name, VType declaredReturn, List<ReturnSite> returns) {}

    private record DelayFrame(Scope bodyScope, Set<Symbol> captures) {}

    private record NullChecks(List<Symbol> whenTrue, List<Symbol> whenFalse) {
        static final NullChecks NONE = new NullChecks(List.of(), List.of());
    }

    private static final class FunctionInfo {
        final AST.FunctionDeclaration declaration;
        final List<VType> paramTypes;
        Symbol symbol;
        Scope parent;
        VType returnType;
        CheckState state = CheckState.UNCHECKED;

        FunctionInfo(AST.FunctionDeclaration declaration, List<VType> paramTypes, VType returnType) {
            this.declaration = declaration;
            this.paramTypes = paramTypes;
            this.returnType = returnType;
        }
    }

    private final EventRegistry events;
    private final JavaInterop interop;
    private final TypeRegistry javaTypes = new TypeRegistry();

    private final Map<AST.Expression, VType> types = new IdentityHashMap<>();
    private final Map<AST.Expression, Symbol> resolved = new IdentityHashMap<>();
    private final Map<AST.Expression, Method> javaMembers = new IdentityHashMap<>();
    private final Map<AST.ScriptEventHandler, Class<?>> handlerEvents = new IdentityHashMap<>();
    private final Map<AST.ScriptEventHandler, List<Method>> eventParams = new IdentityHashMap<>();
    private final Map<AST.FunctionDeclaration, VType.FunctionType> functionTypes = new IdentityHashMap<>();
    private final Map<AST.Statement, Symbol> declarations = new IdentityHashMap<>();
    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private final Map<AST.Expression, Field> javaFields = new IdentityHashMap<>();
    private final Map<AST.Expression, Constructor<?>> javaConstructors = new IdentityHashMap<>();
    private final Map<AST.DelayStatement, List<Symbol>> delayCaptures = new IdentityHashMap<>();
    private final Map<String, List<AnalyzedScript.FieldInfo>> structs = new LinkedHashMap<>();
    private final Map<String, Class<?>> typeAliases = new HashMap<>();

    private static final Map<String, Class<?>> CONSTRUCTIBLE = Map.of(
        "Vector", org.bukkit.util.Vector.class,
        "Location", org.bukkit.Location.class,
        "ItemStack", org.bukkit.inventory.ItemStack.class,
        "NamespacedKey", org.bukkit.NamespacedKey.class
    );

    private static final int MAX_DEPTH = 200;
    private static final int MAX_INFERENCE_CHAIN = 32;

    private final Map<Symbol, FunctionInfo> functions = new IdentityHashMap<>();
    private final Deque<Context> contexts = new ArrayDeque<>();
    private final Deque<DelayFrame> delayFrames = new ArrayDeque<>();

    private boolean used;
    private Scope scriptScope;
    private Set<String> assignedInBodies = Set.of();
    private int depth;
    private boolean depthReported;
    private int inferenceChain;
    private int loopDepth;

    public Analyzer(EventRegistry events, JavaInterop interop) {
        this.events = events;
        this.interop = interop;
    }

    public AnalyzedScript analyze(AST.Script script) {
        if (used) throw new IllegalStateException("An Analyzer checks one script; create a new one for each script");
        used = true;

        try {
            analyzeScript(script);
        } catch (StackOverflowError e) {
            contexts.clear();
            delayFrames.clear();
            error(0, "This script is nested too deeply to check; split it into smaller functions");
        }

        diagnostics.sort((a, b) -> Integer.compare(a.line(), b.line()));
        return new AnalyzedScript(
            script,
            Collections.unmodifiableMap(types),
            Collections.unmodifiableMap(resolved),
            Collections.unmodifiableMap(javaMembers),
            Collections.unmodifiableMap(javaFields),
            Collections.unmodifiableMap(javaConstructors),
            Collections.unmodifiableMap(handlerEvents),
            Collections.unmodifiableMap(eventParams),
            Collections.unmodifiableMap(functionTypes),
            Collections.unmodifiableMap(declarations),
            List.copyOf(diagnostics),
            Collections.unmodifiableMap(delayCaptures),
            Collections.unmodifiableMap(structs)
        );
    }

    private void analyzeScript(AST.Script script) {
        assignedInBodies = collectAssignedInBodies(script);

        Scope global = new Scope(null);
        declareGlobals(global);
        declareUses(script.uses(), global);
        declareStructs(script.structs());
        List<FunctionInfo> topLevelFunctions = declareFunctions(script.functions(), global);

        scriptScope = new Scope(global);
        for (FunctionInfo info : topLevelFunctions) {
            info.parent = scriptScope;
        }

        contexts.push(new Context(ContextKind.TOP_LEVEL, null, null, new ArrayList<>()));
        checkBlock(script.topLevel(), scriptScope);
        contexts.pop();

        for (AST.ScriptEventHandler handler : script.handlers()) {
            checkHandler(handler, scriptScope);
        }

        boolean progress = true;
        while (progress) {
            progress = false;
            for (FunctionInfo info : topLevelFunctions) {
                if (info.state == CheckState.UNCHECKED && !info.paramTypes.contains(null)) {
                    ensureChecked(info);
                    if (info.state != CheckState.UNCHECKED) progress = true;
                }
            }
        }
        for (FunctionInfo info : topLevelFunctions) {
            if (info.state == CheckState.UNCHECKED) {
                error(info.declaration.line(), "Can't tell the parameter types of '" + info.declaration.name() + "' because it's never called; add types like 'a: int'");
            }
        }
    }

    private record PendingBlock(List<AST.Statement> statements, boolean inBody) {}

    private static Set<String> collectAssignedInBodies(AST.Script script) {
        Set<String> names = new HashSet<>();
        Deque<PendingBlock> pending = new ArrayDeque<>();
        pending.push(new PendingBlock(script.topLevel(), false));
        for (AST.FunctionDeclaration function : script.functions()) pending.push(new PendingBlock(function.functionBody(), true));
        for (AST.ScriptEventHandler handler : script.handlers()) pending.push(new PendingBlock(handler.body(), true));

        while (!pending.isEmpty()) {
            PendingBlock block = pending.pop();
            for (AST.Statement statement : block.statements()) {
                switch (statement) {
                    case AST.AssignStatement assign -> {
                        if (block.inBody() && assign.target() instanceof AST.VariableReference ref) names.add(ref.name());
                    }
                    case AST.IfStatement branch -> {
                        pending.push(new PendingBlock(branch.thenBody(), block.inBody()));
                        pending.push(new PendingBlock(branch.elseBody(), block.inBody()));
                    }
                    case AST.FunctionDeclaration nested -> pending.push(new PendingBlock(nested.functionBody(), true));
                    case AST.DelayStatement delay -> {
                        pending.push(new PendingBlock(delay.body(), true));
                    }
                    case AST.WhileStatement loop -> pending.push(new PendingBlock(loop.body(), block.inBody()));
                    case AST.ForStatement loop -> pending.push(new PendingBlock(loop.body(), block.inBody()));
                    case AST.ForEachStatement loop -> pending.push(new PendingBlock(loop.body(), block.inBody()));
                    default -> {}
                }
            }
        }
        return names;
    }

    private void declareGlobals(Scope global) {
        global.declare(new Symbol("Server", new VType.JavaType(Server.class), Symbol.Kind.GLOBAL, 0));
        global.declare(new Symbol("ItemType", new VType.JavaType(ItemType.class), Symbol.Kind.GLOBAL, 0));
        global.declare(new Symbol("BlockType", new VType.JavaType(BlockType.class), Symbol.Kind.GLOBAL, 0));
        global.declare(new Symbol("Material", new VType.JavaType(Material.class), Symbol.Kind.GLOBAL, 0));
        global.declare(new Symbol("Math", new VType.JavaType(Math.class), Symbol.Kind.GLOBAL, 0));
        global.declare(new Symbol("PersistentDataType", new VType.JavaType(PersistentDataType.class), Symbol.Kind.GLOBAL, 0));
        global.declare(new Symbol("Storage", new VType.JavaType(ScriptStorage.class), Symbol.Kind.GLOBAL, 0));
    }

    private void declareUses(List<AST.UseDeclaration> uses, Scope global) {
        for (AST.UseDeclaration use : uses) {
            Class<?> cls;
            Symbol existing = global.lookup(use.name());
            if (existing != null && existing.kind() == Symbol.Kind.GLOBAL && existing.type() instanceof VType.JavaType java) {
                cls = java.cls();
            } else {
                cls = javaTypes.resolve(use.name()).orElse(null);
            }
            if (cls == null) {
                error(use.line(), "Unknown class '" + use.name() + "'");
                continue;
            }

            VType type = new VType.JavaType(cls);
            Symbol taken = global.lookup(use.alias());
            if (taken != null) {
                if (!type.equals(taken.type())) error(use.line(), "'" + use.alias() + "' is already in use");
                continue;
            }
            global.declare(new Symbol(use.alias(), type, Symbol.Kind.GLOBAL, use.line()));
            typeAliases.put(use.alias(), cls);
        }
    }

    private List<FunctionInfo> declareFunctions(List<AST.FunctionDeclaration> declarations, Scope global) {
        List<FunctionInfo> infos = new ArrayList<>();
        for (AST.FunctionDeclaration declaration : declarations) {
            FunctionInfo info = declareFunction(declaration, global);
            if (info != null) infos.add(info);
        }
        return infos;
    }

    private void declareStructs(List<AST.StructDeclaration> declarations) {
        List<AST.StructDeclaration> accepted = new ArrayList<>();
        for (AST.StructDeclaration declaration : declarations) {
            String name = declaration.name();
            if (structs.containsKey(name)) {
                error(declaration.line(), "Strict '" + name + "' is already declared");
            } else if (name.equals("list") || CONSTRUCTIBLE.containsKey(name) || javaTypes.resolve(name).isPresent()) {
                error(declaration.line(), "'" + name + "' is already the name of a type; pick another name for the struct");
            } else {
                structs.put(name, new ArrayList<>());
                accepted.add(declaration);
            }
        }

        for (AST.StructDeclaration declaration : accepted) {
            Set<String> seen = new HashSet<>();
            for (AST.StructField field : declaration.fields()) {
                VType type = resolveType(field.typeName(), declaration.line());
                if (type == null) type = VType.Error.INSTANCE;
                if (!seen.add(field.name())) {
                    error(declaration.line(), "Struct '" + declaration.name() + "' has two fields named '" + field.name() + "'");
                } else if (type.equals(new VType.StructType(declaration.name()))) {
                    error(declaration.line(), "Struct '" + declaration.name() + "' can't contain itself; make the field " + declaration.name() + "?");
                } else {
                    structs.get(declaration.name()).add(new AnalyzedScript.FieldInfo(field.name(), type));
                }
            }
        }
    }

    private FunctionInfo declareFunction(AST.FunctionDeclaration declaration, Scope scope) {
        List<VType> paramTypes = new ArrayList<>();
        boolean topLevel = scope.parent() == null;
        for (AST.FunctionParameter param : declaration.parameters()) {
            if (param.typeName() == null) {
                if (topLevel) {
                    paramTypes.add(null);
                } else {
                    error(declaration.line(), "Parameter '" + param.name() + "' needs a type");
                    paramTypes.add(VType.Error.INSTANCE);
                }
                continue;
            }
            VType type = resolveType(param.typeName(), declaration.line());
            if (type == null) {
                error(declaration.line(), "Parameter '" + param.name() + "' needs a type");
                type = VType.Error.INSTANCE;
            }
            paramTypes.add(type);
        }
        VType returnType = resolveType(declaration.returnType(), declaration.line());

        FunctionInfo info = new FunctionInfo(declaration, paramTypes, returnType);
        Symbol symbol = new Symbol(declaration.name(), new VType.FunctionType(paramTypes, returnType), Symbol.Kind.FUNCTION, declaration.line());
        if (!scope.declare(symbol)) {
            error(declaration.line(), "'" + declaration.name() + "' is already declared");
            return null;
        }
        info.symbol = symbol;
        functions.put(symbol, info);
        return info;
    }

    private void ensureChecked(FunctionInfo info) {
        if (info.state != CheckState.UNCHECKED) return;
        if (inferenceChain >= MAX_INFERENCE_CHAIN) {
            error(info.declaration.line(), "Too many functions depend on each other here; add a return type to '" + info.declaration.name() + "' like ': int'");
            if (info.returnType == null) info.returnType = VType.Error.INSTANCE;
            return;
        }

        int savedDepth = depth;
        int savedLoops = loopDepth;
        depth = 0;
        loopDepth = 0;
        inferenceChain++;
        try {
            checkFunctionBody(info);
        } finally {
            inferenceChain--;
            depth = savedDepth;
            loopDepth = savedLoops;
        }
    }

    private void checkFunctionBody(FunctionInfo info) {
        info.state = CheckState.CHECKING;

        AST.FunctionDeclaration declaration = info.declaration;
        Scope scope = new Scope(info.parent, true);
        for (int i = 0; i < declaration.parameters().size(); i++) {
            AST.FunctionParameter param = declaration.parameters().get(i);
            Symbol symbol = new Symbol(param.name(), info.paramTypes.get(i), Symbol.Kind.PARAM, declaration.line());
            if (!scope.declare(symbol)) {
                error(declaration.line(), "Parameter '" + param.name() + "' is declared twice");
            }
        }

        Context context = new Context(ContextKind.FUNCTION, declaration.name(), info.returnType, new ArrayList<>());
        contexts.push(context);
        checkBlock(declaration.functionBody(), scope);
        contexts.pop();

        boolean returnsOnEveryPath = alwaysReturns(declaration.functionBody(), 0);
        if (info.returnType != null) {
            if (info.returnType != VType.Prim.VOID && !Types.isError(info.returnType) && !returnsOnEveryPath) {
                error(declaration.line(), "Function '" + declaration.name() + "' must return " + withArticle(info.returnType) + " on every path");
            }
        } else {
            info.returnType = inferReturnType(context, returnsOnEveryPath, declaration.line());
        }

        info.state = CheckState.DONE;
        VType.FunctionType functionType = new VType.FunctionType(List.copyOf(info.paramTypes), info.returnType);
        info.symbol.inferType(functionType);
        functionTypes.put(declaration, functionType);
    }

    private VType inferReturnType(Context context, boolean returnsOnEveryPath, int line) {
        boolean withValue = false;
        boolean withoutValue = false;
        VType result = null;

        for (ReturnSite site : context.returns()) {
            if (site.type() == VType.Prim.VOID) {
                withoutValue = true;
                continue;
            }
            withValue = true;
            if (result != null && Types.isError(result)) continue;

            VType unified = unify(result, site.type());
            if (unified == null) {
                error(site.line(), "Function '" + context.name() + "' returns both " + Types.describe(result) + " and " + Types.describe(site.type()) + "; add a return type like ': " + Types.describe(result) + "'");
                result = VType.Error.INSTANCE;
            } else {
                result = unified;
            }
        }

        if (!withValue) return VType.Prim.VOID;
        if (withoutValue) {
            error(line, "Function '" + context.name() + "' returns a value in some places but not others");
            return VType.Error.INSTANCE;
        }
        if (!returnsOnEveryPath) {
            error(line, "Function '" + context.name() + "' doesn't return a value on every path");
        }
        if (isEmptyList(result)) {
            error(line, "Function '" + context.name() + "' only returns an empty list; add a return type like ': list<int>'");
            return VType.Error.INSTANCE;
        }
        if (result == VType.Prim.NULL) {
            error(line, "Function '" + context.name() + "' only returns null; add a return type like ': string?'");
            return VType.Error.INSTANCE;
        }
        return result;
    }

    private static VType unify(VType a, VType b) {
        if (a == null) return b;
        if (Types.isError(a) || Types.isError(b)) return VType.Error.INSTANCE;
        if (a.equals(b)) return a;
        if (a == VType.Prim.NULL) return Types.makeNullable(b);
        if (b == VType.Prim.NULL) return Types.makeNullable(a);

        boolean nullable = Types.isNullable(a) || Types.isNullable(b);
        VType left = Types.stripNullable(a);
        VType right = Types.stripNullable(b);

        VType merged = null;
        if (left.equals(right)) merged = left;
        else if (Types.isNumeric(left) && Types.isNumeric(right)) merged = Types.widerNumeric(left, right);
        else if (Types.isAssignable(left, right)) merged = left;
        else if (Types.isAssignable(right, left)) merged = right;

        if (merged == null) return null;
        return nullable ? Types.makeNullable(merged) : merged;
    }

    private void checkHandler(AST.ScriptEventHandler handler, Scope parent) {
        Scope scope = new Scope(parent, true);
        VType eventType = VType.Error.INSTANCE;

        var eventClass = events.resolve(handler.eventName());
        if (eventClass.isPresent()) {
            handlerEvents.put(handler, eventClass.get());
            eventType = new VType.JavaType(eventClass.get());
        } else {
            error(handler.line(), "Unknown event '" + handler.eventName() + "'");
        }

        List<Method> getters = new ArrayList<>();
        for (HandlerParameter param : handler.parameters()) {
            String typeName = param.typeName() == null ? null : param.typeName().name();
            VType paramType = eventType;
            Method property = null;
            if (eventClass.isPresent()) {
                property = bindEventParam(handler, param.name(), typeName, eventClass.get());
                if (property != null) {
                    paramType = Types.fromJava(property.getReturnType());
                } else if (typeName != null && !JavaInterop.isOfType(eventClass.get(), typeName)) {
                    paramType = VType.Error.INSTANCE;
                }
            }
            getters.add(property);
            if (!scope.declare(new Symbol(param.name(), paramType, Symbol.Kind.EVENT_PARAM, handler.line()))) {
                error(handler.line(), "Parameter '" + param.name() + "' is declared twice");
            }
        }
        eventParams.put(handler, getters);

        contexts.push(new Context(ContextKind.HANDLER, handler.eventName(), VType.Prim.VOID, new ArrayList<>()));
        checkBlock(handler.body(), scope);
        contexts.pop();
    }


    private Method bindEventParam(AST.ScriptEventHandler handler, String name, String typeName, Class<?> eventClass) {
        String event = eventClass.getSimpleName();
        Method byName = interop.findGetter(eventClass, name).method();

        if (typeName == null) return byName;
        if (JavaInterop.isOfType(eventClass, typeName)) return null;

        if (byName != null) {
            if (JavaInterop.isOfType(byName.getReturnType(), typeName)) return byName;
            error(handler.line(), "'" + name + "' on " + event + " is " + Types.describe(Types.fromJava(byName.getReturnType())) + ", not " + typeName);
            return null;
        }

        List<Method> byType = interop.findGettersOfType(eventClass, typeName);
        if (byType.size() == 1) return byType.getFirst();
        if (byType.isEmpty()) {
            error(handler.line(), event + " has no " + typeName + " to give '" + name + "'");
        } else {
            String options = String.join(
                ", ",
                byType.stream()
                    .map((Method m) -> m.getName())
                    .toList()
            );
            error(handler.line(), event + " has more than one " + typeName + " (" + options + "); name the parameter after the one you want");
        }
        return null;
    }

    private void checkBlock(List<AST.Statement> statements, Scope scope) {
        for (AST.Statement statement : statements) {
            checkStatement(statement, scope);
        }
    }

    private void checkStatement(AST.Statement statement, Scope scope) {
        if (!enter(statement.line())) return;
        try {
            switch (statement) {
                case AST.LocalDeclaration s -> checkLocal(s, scope);
                case AST.AssignStatement s -> checkAssign(s, scope);
                case AST.IfStatement s -> checkIf(s, scope);
                case AST.ReturnStatement s -> checkReturn(s, scope);
                case AST.ExpressionStatement s -> checkExpression(s.expression(), scope);
                case AST.FunctionDeclaration s -> checkNestedFunction(s, scope);
                case AST.DelayStatement s -> checkDelay(s, scope);
                case AST.WhileStatement s -> checkWhile(s, scope);
                case AST.ForStatement s -> checkFor(s, scope);
                case AST.ForEachStatement s -> checkForEach(s, scope);
                case AST.BreakStatement s -> requireLoop(s.line(), "break");
                case AST.ContinueStatement s -> requireLoop(s.line(), "continue");
            }
        } finally {
            depth--;
        }
    }

    private boolean enter(int line) {
        if (depth >= MAX_DEPTH) {
            if (!depthReported) {
                error(line, "This is nested too deeply; split it into smaller pieces or functions");
                depthReported = true;
            }
            return false;
        }
        depth++;
        return true;
    }

    private void checkNestedFunction(AST.FunctionDeclaration declaration, Scope scope) {
        FunctionInfo info = declareFunction(declaration, scope);
        if (info == null) return;
        info.parent = scope;
        ensureChecked(info);
    }

    private void checkLocal(AST.LocalDeclaration statement, Scope scope) {
        String name = statement.name();
        int line = statement.line();
        VType declared = resolveType(statement.typeName(), line);
        VType initial = statement.initializer() == null ? null : checkExpression(statement.initializer(), scope);

        VType type;
        if (declared == null) {
            if (initial == null) {
                type = null;
            } else if (initial == VType.Prim.NULL) {
                error(line, "Can't tell the type of '" + name + "' from null; add a type like 'local " + name + ": string? = null'");
                type = VType.Error.INSTANCE;
            } else if (isEmptyList(initial)) {
                error(line, "Can't tell the item type of an empty list; add a type like 'local " + name + ": list<int> = []'");
                type = VType.Error.INSTANCE;
            } else if (!requireValue(initial, line)) {
                type = VType.Error.INSTANCE;
            } else {
                type = initial;
            }
        } else {
            type = declared;
            if (initial != null) initial = fitListLiteral(statement.initializer(), initial, declared);
            if (initial != null && requireValue(initial, line) && !Types.isAssignable(declared, initial)) {
                error(line, "Can't put " + Types.describe(initial) + " into '" + name + "', which is " + Types.describe(declared));
            }
        }

        Symbol symbol = new Symbol(name, type, Symbol.Kind.LOCAL, line, initial == null);
        if (!scope.declare(symbol)) {
            error(line, "'" + name + "' is already declared here");
            return;
        }
        declarations.put(statement, symbol);
        if (initial == null) {
            scope.narrow(symbol, type == null ? VType.Prim.NULL : Types.makeNullable(type));
        } else if (Types.isNullable(type) && !Types.isNullable(initial) && !Types.isError(initial)) {
            scope.narrow(symbol, Types.stripNullable(type));
        }
    }

    private void checkAssign(AST.AssignStatement statement, Scope scope) {
        int line = statement.line();
        VType value = checkExpression(statement.value(), scope);
        boolean hasValue = requireValue(value, line);

        switch (statement.target()) {
            case AST.VariableReference target -> {
                Symbol symbol = scope.lookup(target.name());
                if (symbol == null) {
                    error(line, "Unknown variable '" + target.name() + "'");
                    return;
                }
                resolved.put(target, symbol);

                switch (symbol.kind()) {
                    case FUNCTION -> {
                        error(line, "Can't assign to function '" + symbol.name() + "'");
                        return;
                    }
                    case GLOBAL -> {
                        error(line, "'" + symbol.name() + "' can't be reassigned");
                        return;
                    }
                    case EVENT_PARAM -> {
                        error(line, "Event parameter '" + symbol.name() + "' can't be reassigned");
                        return;
                    }
                    case LOOP -> {
                        error(line, "Loop variable '" + symbol.name() + "' can't be changed; copy it into a local first");
                        return;
                    }
                    default -> {}
                }

                if (!delayFrames.isEmpty() && isCapturable(symbol) && delayFrames.peek().bodyScope().parent().canSee(symbol)) {
                    error(line, "Can't change '" + symbol.name() + "' inside a delay; it's a copy of the value. Use a top-level variable instead");
                    return;
                }

                if (symbol.type() == null) {
                    if (value == VType.Prim.NULL) {
                        error(line, "Can't tell the type of '" + symbol.name() + "' from null; give it a type like 'local " + symbol.name() + ": string?'");
                        symbol.inferType(VType.Error.INSTANCE);
                    } else {
                        if (isEmptyList(value)) {
                            error(line, "Can't tell the item type of an empty list; give '" + symbol.name() + "' a type like 'local " + symbol.name() + ": list<int>'");
                            value = VType.Error.INSTANCE;
                        }
                        symbol.inferType(hasValue ? value : VType.Error.INSTANCE);
                    }
                } else if (hasValue && !Types.isAssignable(symbol.type(), value = fitListLiteral(statement.value(), value, symbol.type()))) {
                    error(line, "Can't put " + Types.describe(value) + " into '" + symbol.name() + "', which is " + Types.describe(symbol.type()));
                }
                types.put(target, symbol.type());
                scope.narrow(symbol, Types.isNullable(value) ? symbol.type() : Types.stripNullable(symbol.type()));
            }
            case AST.MemberAccess target -> {
                VType owner = checkExpression(target.target(), scope);

                if (Types.stripNullable(owner) instanceof VType.StructType struct) {
                    if (Types.isNullable(owner)) {
                        error(line, "Can't use '." + target.memberName() + "' here because the value might be null; check it with '!= null' first");
                        return;
                    }
                    VType field = structFieldType(struct, target.memberName());
                    if (field == null) {
                        error(line, struct.name() + " has no field '" + target.memberName() + "'");
                        return;
                    }
                    if (hasValue) {
                        value = fitListLiteral(statement.value(), value, field);
                        if (!Types.isAssignable(field, value)) {
                            error(line, "Can't put " + Types.describe(value) + " into '" + target.memberName() + "', which is " + Types.describe(field));
                        }
                    }
                    types.put(target, field);
                    return;
                }

                Class<?> ownerClass = javaOwner(owner, target.line(), target.memberName());
                if (ownerClass == null || !hasValue) return;

                JavaInterop.Resolution setter = interop.findSetter(ownerClass, target.memberName(), value);
                if (setter.error() != null) {
                    error(line, setter.error());
                    return;
                }
                javaMembers.put(target, setter.method());
                types.put(target, Types.fromJava(setter.method().getParameterTypes()[0]));
                forgetNullChecks(scope, scriptScope);
            }
        }
    }

    private void checkIf(AST.IfStatement statement, Scope scope) {
        VType condition = checkExpression(statement.condition(), scope);
        requireBool(condition, statement.line(), "The if condition");

        NullChecks checks = nullChecks(statement.condition(), scope, 0);
        Scope thenScope = new Scope(scope);
        Scope elseScope = new Scope(scope);
        narrowAll(thenScope, checks.whenTrue());
        narrowAll(elseScope, checks.whenFalse());

        checkBlock(statement.thenBody(), thenScope);
        checkBlock(statement.elseBody(), elseScope);

        boolean thenEnds = alwaysReturns(statement.thenBody(), 0);
        boolean elseEnds = alwaysReturns(statement.elseBody(), 0);
        Set<Symbol> touched = thenScope.ownNarrowed();
        touched.addAll(elseScope.ownNarrowed());

        for (Symbol symbol : touched) {
            if (scope.lookup(symbol.name()) != symbol) continue;
            VType merged = mergeBranches(thenEnds ? null : thenScope.typeOf(symbol), elseEnds ? null : elseScope.typeOf(symbol));
            if (merged != null && !merged.equals(scope.typeOf(symbol))) {
                scope.narrow(symbol, merged);
            }
        }
    }

    private static VType mergeBranches(VType a, VType b) {
        if (a == null) return b;
        if (b == null) return a;
        if (a.equals(b)) return a;
        if (Types.isError(a) || Types.isError(b)) return VType.Error.INSTANCE;
        if (a == VType.Prim.NULL) return Types.makeNullable(b);
        if (b == VType.Prim.NULL) return Types.makeNullable(a);
        return Types.makeNullable(Types.stripNullable(a));
    }

    private void checkReturn(AST.ReturnStatement statement, Scope scope) {
        int line = statement.line();
        VType value = statement.value() == null ? VType.Prim.VOID : checkExpression(statement.value(), scope);
        Context context = contexts.peek();

        if (context == null || context.kind() == ContextKind.TOP_LEVEL) {
            error(line, "'return' can only be used inside a function or event handler");
            return;
        }
        if (context.kind() == ContextKind.HANDLER) {
            if (statement.value() != null) error(line, "Event handlers can't return a value");
            return;
        }
        if (context.kind() == ContextKind.DELAY) {
            if (statement.value() != null) error(line, "A delay block can't return a value");
            return;
        }

        VType declared = context.declaredReturn();
        if (declared == null) {
            context.returns().add(new ReturnSite(value, line));
            return;
        }
        if (statement.value() == null) {
            if (declared != VType.Prim.VOID) error(line, "Function '" + context.name() + "' must return " + withArticle(declared));
        } else if (requireValue(value, line) && !Types.isAssignable(declared, value = fitListLiteral(statement.value(), value, declared))) {
            error(line, "Function '" + context.name() + "' returns " + Types.describe(declared) + ", not " + Types.describe(value));
        }
    }

    private void checkDelay(AST.DelayStatement statement, Scope scope) {
        VType duration = checkExpression(statement.duration(), scope);

        if (requireNumeric(duration, statement.line(), "The delay time") && duration != VType.Prim.INT && duration != VType.Prim.LONG) {
            error(statement.line(), "The delay time must be a whole number of milliseconds, not " + Types.describe(duration));
        }

        Scope bodyScope = new Scope(scope, true);
        DelayFrame frame = new DelayFrame(bodyScope, new LinkedHashSet<>());
        contexts.push(new Context(ContextKind.DELAY, null, VType.Prim.VOID, new ArrayList<>()));
        delayFrames.push(frame);
        int savedLoops = loopDepth;
        loopDepth = 0;
        checkBlock(statement.body(), bodyScope);
        loopDepth = savedLoops;
        delayFrames.pop();
        contexts.pop();

        delayCaptures.put(statement, List.copyOf(frame.captures()));
    }

    private void requireLoop(int line, String keyword) {
        if (loopDepth == 0) error(line, "'" + keyword + "' can only be used inside a while or for loop");
    }

    private void checkWhile(AST.WhileStatement statement, Scope scope) {
        List<Symbol> changed = changedByLoop(statement.condition(), statement.body(), scope);
        Scope loopScope = enterLoop(changed, scope);

        VType condition = checkExpression(statement.condition(), loopScope);
        requireBool(condition, statement.line(), "The while condition");

        Scope bodyScope = new Scope(loopScope);
        narrowAll(bodyScope, nullChecks(statement.condition(), loopScope, 0).whenTrue());
        checkLoopBody(statement.body(), bodyScope);

        leaveLoop(changed, scope);
        if (!breaksOut(statement.body(), 0)) {
            narrowAll(scope, nullChecks(statement.condition(), scope, 0).whenFalse());
        }
    }

    private void checkFor(AST.ForStatement statement, Scope scope) {
        int line = statement.line();
        VType start = checkExpression(statement.start(), scope);
        VType end = checkExpression(statement.end(), scope);
        VType step = statement.step() == null ? VType.Prim.INT : checkExpression(statement.step(), scope);

        boolean numeric = requireNumeric(start, line, "The loop start")
            & requireNumeric(end, line, "The loop end")
            & requireNumeric(step, line, "The loop step");
        VType type = numeric ? Types.widerNumeric(Types.widerNumeric(start, end), step) : VType.Error.INSTANCE;
        if (statement.step() != null && isZeroLiteral(unwrapNegation(statement.step()))) {
            error(line, "The loop step can't be 0; the loop would never finish");
        }

        List<Symbol> changed = changedByLoop(null, statement.body(), scope);
        Scope bodyScope = new Scope(enterLoop(changed, scope));
        Symbol variable = new Symbol(statement.variable(), type, Symbol.Kind.LOOP, line);
        bodyScope.declare(variable);
        declarations.put(statement, variable);
        checkLoopBody(statement.body(), bodyScope);

        leaveLoop(changed, scope);
    }

    private void checkLoopBody(List<AST.Statement> body, Scope bodyScope) {
        loopDepth++;
        try {
            checkBlock(body, bodyScope);
        } finally {
            loopDepth--;
        }
    }

    private List<Symbol> changedByLoop(AST.Expression condition, List<AST.Statement> body, Scope scope) {
        LoopEffects effects = loopEffects(condition, body);
        List<Symbol> changed = new ArrayList<>();
        for (Symbol symbol : scope.narrowedInView()) {
            if (scope.lookup(symbol.name()) != symbol) continue;
            if (effects.assigned().contains(symbol.name())
                || (effects.calls() && assignedInBodies.contains(symbol.name()))) {
                changed.add(symbol);
            }
        }
        for (String name : effects.assigned()) {
            Symbol symbol = scope.lookup(name);
            if (symbol != null && symbol.type() == null && !changed.contains(symbol)) changed.add(symbol);
        }
        return changed;
    }

    private static Scope enterLoop(List<Symbol> changed, Scope scope) {
        Scope loopScope = new Scope(scope);
        for (Symbol symbol : changed) {
            VType outside = Scope.outsideType(symbol);
            if (outside != null) loopScope.narrow(symbol, outside);
        }
        return loopScope;
    }

    private record LoopEffects(Set<String> assigned, boolean calls) {}

    private static LoopEffects loopEffects(AST.Expression condition, List<AST.Statement> body) {
        Set<String> assigned = new HashSet<>();
        boolean calls = false;
        Deque<Object> pending = new ArrayDeque<>(body);
        if (condition != null) pending.push(condition);

        while (!pending.isEmpty()) {
            Object node = pending.pop();
            switch (node) {
                case AST.AssignStatement s -> {
                    if (s.target() instanceof AST.VariableReference ref) assigned.add(ref.name());
                    else calls = true;
                    pending.push(s.value());
                }
                case AST.LocalDeclaration s -> { if (s.initializer() != null) pending.push(s.initializer()); }
                case AST.IfStatement s -> {
                    pending.push(s.condition());
                    pending.addAll(s.thenBody());
                    pending.addAll(s.elseBody());
                }
                case AST.ExpressionStatement s -> pending.push(s.expression());
                case AST.ReturnStatement s -> { if (s.value() != null) pending.push(s.value()); }
                case AST.WhileStatement s -> {
                    pending.push(s.condition());
                    pending.addAll(s.body());
                }
                case AST.ForStatement s -> {
                    pending.push(s.start());
                    pending.push(s.end());
                    if (s.step() != null) pending.push(s.step());
                    pending.addAll(s.body());
                }
                case AST.ForEachStatement s -> {
                    pending.push(s.iterable());
                    pending.addAll(s.body());
                }
                case AST.DelayStatement s -> pending.push(s.duration());
                case AST.Call e -> {
                    calls = true;
                    pending.push(e.callee());
                    pending.addAll(e.arguments());
                }
                case AST.Binary e -> {
                    pending.push(e.left());
                    pending.push(e.right());
                }
                case AST.Unary e -> pending.push(e.operand());
                case AST.MemberAccess e -> pending.push(e.target());
                case AST.InterpolatedString e -> pending.addAll(e.parts());
                case AST.ListLiteral e -> pending.addAll(e.elements());
                default -> {}
            }
        }
        return new LoopEffects(assigned, calls);
    }

    private static boolean breaksOut(List<AST.Statement> statements, int level) {
        if (level >= MAX_DEPTH) return true;
        for (AST.Statement statement : statements) {
            if (statement instanceof AST.BreakStatement) return true;
            if (statement instanceof AST.IfStatement branch
                && (breaksOut(branch.thenBody(), level + 1) || breaksOut(branch.elseBody(), level + 1))) return true;
        }
        return false;
    }

    private static AST.Expression unwrapNegation(AST.Expression expression) {
        return expression instanceof AST.Unary unary && unary.operator() == TokenType.MINUS ? unary.operand() : expression;
    }

    private void leaveLoop(List<Symbol> changed, Scope scope) {
        for (Symbol symbol : changed) {
            VType outside = Scope.outsideType(symbol);
            if (outside != null) scope.narrow(symbol, outside);
        }
    }

    private VType checkExpression(AST.Expression expression, Scope scope) {
        if (!enter(expression.line())) {
            types.put(expression, VType.Error.INSTANCE);
            return VType.Error.INSTANCE;
        }
        try {
            VType type = switch (expression) {
                case AST.Literal e -> checkLiteral(e, false);
                case AST.VariableReference e -> checkVariable(e, scope);
                case AST.Unary e -> checkUnary(e, scope);
                case AST.Binary e -> checkBinary(e, scope);
                case AST.MemberAccess e -> checkMemberAccess(e, scope);
                case AST.Call e -> checkCall(e, scope);
                case AST.InterpolatedString e -> checkInterpolated(e, scope);
                case AST.ListLiteral e -> checkListLiteral(e, scope);
            };
            types.put(expression, type);
            return type;
        } finally {
            depth--;
        }
    }

    private VType checkLiteral(AST.Literal expression, boolean negated) {
        return switch (expression.token().type()) {
            case INT_LIT -> {
                String digits = expression.token().lexeme();
                try {
                    Integer.parseInt(negated ? "-" + digits : digits);
                } catch (NumberFormatException e) {
                    error(expression.line(), "Number " + (negated ? "-" : "") + digits + " doesn't fit in an int; add L to make it a long, like " + digits + "L");
                }
                yield VType.Prim.INT;
            }
            case LONG_LIT -> {
                String digits = expression.token().lexeme();
                try {
                    Long.parseLong(negated ? "-" + digits : digits);
                } catch (NumberFormatException e) {
                    error(expression.line(), "Number " + (negated ? "-" : "") + digits + " doesn't fit in a long");
                }
                yield VType.Prim.LONG;
            }
            case FLOAT_LIT -> VType.Prim.FLOAT;
            case DOUBLE_LIT -> VType.Prim.DOUBLE;
            case STRING_LIT -> VType.Prim.STRING;
            case TRUE, FALSE -> VType.Prim.BOOL;
            case NULL -> VType.Prim.NULL;
            default -> {
                error(expression.line(), "Unexpected literal '" + expression.token().lexeme() + "'");
                yield VType.Error.INSTANCE;
            }
        };
    }

    private VType checkVariable(AST.VariableReference expression, Scope scope) {
        Symbol symbol = scope.lookup(expression.name());
        if (symbol == null) {
            error(expression.line(), "Unknown variable '" + expression.name() + "'");
            return VType.Error.INSTANCE;
        }
        resolved.put(expression, symbol);
        noteCapture(symbol);
        if (symbol.kind() == Symbol.Kind.FUNCTION) {
            error(expression.line(), "'" + expression.name() + "' is a function; call it like " + expression.name() + "(...)");
            return VType.Error.INSTANCE;
        }
        VType type = scope.typeOf(symbol);
        if (symbol.type() == null || type == VType.Prim.NULL) {
            error(expression.line(), "'" + expression.name() + "' is used before it's given a value");
            return VType.Error.INSTANCE;
        }
        return type;
    }

    private VType checkUnary(AST.Unary expression, Scope scope) {
        int line = expression.line();
        if (expression.operator() == TokenType.MINUS
            && expression.operand() instanceof AST.Literal literal
            && (literal.token().type() == TokenType.INT_LIT || literal.token().type() == TokenType.LONG_LIT)) {
            VType type = checkLiteral(literal, true);
            types.put(literal, type);
            return type;
        }

        VType operand = checkExpression(expression.operand(), scope);

        if (expression.operator() == TokenType.MINUS) {
            return requireNumeric(operand, line, "'-'") ? operand : VType.Error.INSTANCE;
        }
        requireBool(operand, line, "'not'");
        return VType.Prim.BOOL;
    }

    private VType checkBinary(AST.Binary expression, Scope scope) {
        TokenType op = expression.operator();
        int line = expression.line();

        if (op == TokenType.AND || op == TokenType.OR) {
            VType left = checkExpression(expression.left(), scope);
            NullChecks leftChecks = nullChecks(expression.left(), scope, 0);
            Scope rightScope = new Scope(scope);
            narrowAll(rightScope, op == TokenType.AND ? leftChecks.whenTrue() : leftChecks.whenFalse());
            VType right = checkExpression(expression.right(), rightScope);

            String symbol = op == TokenType.AND ? "'and'" : "'or'";
            requireBool(left, line, "The left side of " + symbol);
            requireBool(right, line, "The right side of " + symbol);
            return VType.Prim.BOOL;
        }

        VType left = checkExpression(expression.left(), scope);
        VType right = checkExpression(expression.right(), scope);
        if (Types.isError(left) || Types.isError(right)) {
            return switch (op) {
                case PLUS, MINUS, STAR, SLASH -> VType.Error.INSTANCE;
                default -> VType.Prim.BOOL;
            };
        }

        return switch (op) {
            case PLUS, MINUS, STAR, SLASH -> {
                if (op == TokenType.PLUS && (left == VType.Prim.STRING || right == VType.Prim.STRING)) {
                    error(line, "'+' only works on numbers; join strings with \"${a}${b}\"");
                    yield VType.Error.INSTANCE;
                }
                String symbol = "'" + switch (op) { case PLUS -> "+"; case MINUS -> "-"; case STAR -> "*"; default -> "/"; } + "'";
                boolean ok = requireNumeric(left, line, symbol) & requireNumeric(right, line, symbol);
                if (!ok) yield VType.Error.INSTANCE;
                VType result = Types.widerNumeric(left, right);
                if (op == TokenType.SLASH && Types.numericRank(result) <= 1 && isZeroLiteral(expression.right())) {
                    error(line, "Dividing a whole number by 0 stops the script; check the divisor first");
                }
                yield result;
            }
            case LESS_THAN, GREATER_THAN, LESS_THAN_EQUALS, GREATER_THAN_EQUALS -> {
                requireNumeric(left, line, "Comparison");
                requireNumeric(right, line, "Comparison");
                yield VType.Prim.BOOL;
            }
            case EQUALS, NOT_EQUALS -> {
                if (!requireValue(left, line) | !requireValue(right, line)) yield VType.Prim.BOOL;
                if (!Types.isComparable(left, right) && !isDeclaredNullableCheck(expression)) {
                    if (left == VType.Prim.NULL || right == VType.Prim.NULL) {
                        VType other = left == VType.Prim.NULL ? right : left;
                        error(line, capitalize(withArticle(other)) + " can never be null, so this check is always the same");
                    } else {
                        error(line, "Can't compare " + Types.describe(left) + " with " + Types.describe(right));
                    }
                } else {
                    checkEnumName(expression.left(), right, line);
                    checkEnumName(expression.right(), left, line);
                }
                yield VType.Prim.BOOL;
            }
            default -> {
                error(line, "Unknown operator " + op);
                yield VType.Error.INSTANCE;
            }
        };
    }

    private void checkEnumName(AST.Expression text, VType other, int line) {
        if (!(text instanceof AST.Literal literal) || literal.token().type() != TokenType.STRING_LIT) return;
        if (!(Types.stripNullable(other) instanceof VType.JavaType java) || !java.cls().isEnum()) return;

        Object[] constants;
        try {
            constants = java.cls().getEnumConstants();
        } catch (LinkageError e) {
            return;
        }
        if (constants == null) return;
        String name = literal.token().lexeme();
        for (Object constant : constants) {
            if (((Enum<?>) constant).name().equals(name)) return;
        }
        error(line, java.cls().getSimpleName() + " has no constant '" + name + "', so this check is always the same");
    }

    private VType checkMemberAccess(AST.MemberAccess expression, Scope scope) {
        if (expression.target() instanceof AST.VariableReference ref) {
            Symbol sym = scope.lookup(ref.name());
            if (sym != null && sym.kind() == Symbol.Kind.GLOBAL && sym.type() instanceof VType.JavaType java && (java.cls().isEnum() || java.cls().isInterface())) {
                Class<?> cls = ((VType.JavaType) sym.type()).cls();
                try {
                    Field field = cls.getField(expression.memberName());
                    if (!Modifier.isStatic(field.getModifiers())) throw new NoSuchFieldException();
                    javaFields.put(expression, field);
                    return Types.fromJava(field.getType());
                } catch (NoSuchFieldException e) {
                    error(expression.line(), cls.getSimpleName() + " has no constant '" + expression.memberName() + "'");
                    return VType.Error.INSTANCE;
                }
            }
        }
        VType owner = checkExpression(expression.target(), scope);
        if (owner instanceof VType.ListType list) {
            if (expression.memberName().equals("size")) return VType.Prim.INT;
            if (expression.memberName().equals("empty") || expression.memberName().equals("isEmpty")) return VType.Prim.BOOL;
            error(expression.line(), Types.describe(list) + " has no property '" + expression.memberName() + "'; use size or empty");
            return VType.Error.INSTANCE;
        }

        if (Types.stripNullable(owner) instanceof VType.StructType struct) {
            if (Types.isNullable(owner)) {
                error(expression.line(), "Can't use '." + expression.memberName() + "' here because the value might be null; check it with '!= null' first");
                return VType.Error.INSTANCE;
            }
            VType field = structFieldType(struct, expression.memberName());
            if (field == null) {
                error(expression.line(), struct.name() + " has no field '" + expression.memberName() + "'");
                return VType.Error.INSTANCE;
            }
            return field;
        }

        Class<?> ownerClass = javaOwner(owner, expression.line(), expression.memberName());
        if (ownerClass == null) return VType.Error.INSTANCE;

        JavaInterop.Resolution getter = interop.findGetter(ownerClass, expression.memberName());
        if (getter.error() != null) {
            error(expression.line(), getter.error());
            return VType.Error.INSTANCE;
        }
        javaMembers.put(expression, getter.method());
        return Types.fromJava(getter.method().getReturnType());
    }

    private VType checkConversion(String name, List<VType> args, int line) {
        VType target = switch (name) {
            case "toInt" -> VType.Prim.INT;
            case "toLong" -> VType.Prim.LONG;
            case "toFloat" -> VType.Prim.FLOAT;
            case "toDouble" -> VType.Prim.DOUBLE;
            default -> null;
        };
        if (target == null) return null;
        if (args == null) return VType.Error.INSTANCE;
        if (args.size() != 1) {
            error(line, "'" + name + "' takes 1 argument but got " + args.size());
            return VType.Error.INSTANCE;
        }
        if (!requireNumeric(args.get(0), line, "'" + name + "'")) return VType.Error.INSTANCE;
        return target;
    }

    private VType checkCall(AST.Call expression, Scope scope) {
        int line = expression.line();

        if (expression.callee() instanceof AST.MemberAccess member) {
            VType owner = checkExpression(member.target(), scope);
            List<VType> args = checkArguments(expression.arguments(), scope);
            if (Types.stripNullable(owner) instanceof VType.ListType list) {
                if (Types.isNullable(owner)) {
                    error(line, "Can't use '." + member.memberName() + "' here because the list might be null; check it with '!= null' first");
                    return VType.Error.INSTANCE;
                }
                return args == null ? VType.Error.INSTANCE : checkListCall(list, member.memberName(), args, line);
            }
            Class<?> ownerClass = javaOwner(owner, member.line(), member.memberName());
            if (ownerClass == null || args == null) return VType.Error.INSTANCE;

            JavaInterop.Resolution method = interop.findMethod(ownerClass, member.memberName(), args);
            if (method.method() == null && isGlobalName(member.target(), scope)) {
                JavaInterop.Resolution found = interop.findStaticMethod(ownerClass, member.memberName(), args);
                if (found.method() != null) method = found;
            }
            if (method.error() != null) {
                error(line, method.error());
                return VType.Error.INSTANCE;
            }
            javaMembers.put(expression, method.method());
            forgetNullChecks(scope, scriptScope);
            return inferJavaReturnType(method.method(), args, expression.arguments()); 
        }

        if (expression.callee() instanceof AST.VariableReference reference) {
            List<VType> args = checkArguments(expression.arguments(), scope);
            Symbol symbol = scope.lookup(reference.name());
            if (symbol == null) {
                VType conversion = checkConversion(reference.name(), args, line);
                if (conversion != null) return conversion;

                List<AnalyzedScript.FieldInfo> fields = structs.get(reference.name());
                if (fields != null) {
                    if (args == null) return VType.Error.INSTANCE;
                    if (args.size() != fields.size()) {
                        error(line, "'" + reference.name() + "' has " + fields.size() + " field(s) but got " + args.size());
                        return VType.Error.INSTANCE;
                    }
                    for (int i = 0; i < fields.size(); i++) {
                        VType expected = fields.get(i).type();
                        VType actual = fitListLiteral(expression.arguments().get(i), args.get(i), expected);
                        if (!Types.isAssignable(expected, actual)) {
                            error(line, "Field '" + fields.get(i).name() + "' of " + reference.name() + " is " + Types.describe(expected) + ", not " + Types.describe(actual));
                        }
                    }
                    return new VType.StructType(reference.name());
                }

                Class<?> constructible = CONSTRUCTIBLE.get(reference.name());
                if (constructible != null) {
                    if (args == null) return VType.Error.INSTANCE;
                    JavaInterop.ConstructorResolution made = interop.findConstructor(constructible, args);
                    if (made.error() != null) {
                        error(line, made.error());
                        return VType.Error.INSTANCE;
                    }
                    javaConstructors.put(expression, made.constructor());
                    return new VType.JavaType(constructible);
                }

                error(line, "Unknown function '" + reference.name() + "'");
                return VType.Error.INSTANCE;
            }
            resolved.put(reference, symbol);
            FunctionInfo info = functions.get(symbol);
            if (info == null) {
                error(line, "'" + reference.name() + "' is not a function");
                return VType.Error.INSTANCE;
            }

            for (int i = 0; i < info.paramTypes.size(); i++) {
                if (info.paramTypes.get(i) != null) continue;
                if (args != null && i < args.size()) inferParam(info, i, args.get(i), line);
                else info.paramTypes.set(i, VType.Error.INSTANCE);
            }

            if (args != null) {
                for (int i = 0; i < args.size() && i < info.paramTypes.size(); i++) {
                    args.set(i, fitListLiteral(expression.arguments().get(i), args.get(i), info.paramTypes.get(i)));
                }
                checkFunctionArguments(info, args, line);
            }
            forgetNullChecks(scope, info.parent);

            if (info.returnType == null) ensureChecked(info);
            if (info.returnType == null) {
                error(line, "Can't work out what '" + reference.name() + "' returns because it calls itself; add a return type like ': int'");
                return VType.Error.INSTANCE;
            }
            return info.returnType;
        }

        checkExpression(expression.callee(), scope);
        checkArguments(expression.arguments(), scope);
        error(line, "This can't be called");
        return VType.Error.INSTANCE;
    }

    private List<VType> checkArguments(List<AST.Expression> arguments, Scope scope) {
        List<VType> argTypes = new ArrayList<>();
        boolean ok = true;
        for (AST.Expression argument : arguments) {
            VType type = checkExpression(argument, scope);
            ok &= requireValue(type, argument.line());
            argTypes.add(type);
        }
        return ok ? argTypes : null;
    }

    private void checkFunctionArguments(FunctionInfo info, List<VType> args, int line) {
        String name = info.declaration.name();
        if (args.size() != info.paramTypes.size()) {
            error(line, "'" + name + "' takes " + info.paramTypes.size() + " argument(s) but got " + args.size());
            return;
        }
        for (int i = 0; i < args.size(); i++) {
            if (!Types.isAssignable(info.paramTypes.get(i), args.get(i))) {
                String param = info.declaration.parameters().get(i).name();
                error(line, "Argument '" + param + "' of '" + name + "' must be " + Types.describe(info.paramTypes.get(i)) + ", not " + Types.describe(args.get(i)));
            }
        }
    }

    private void inferParam(FunctionInfo info, int index, VType arg, int line) {
        String param = info.declaration.parameters().get(index).name();
        if (arg == VType.Prim.NULL || arg == VType.Prim.VOID || isEmptyList(arg)) {
            error(line, "Can't tell the type of '" + param + "' in '" + info.declaration.name() + "' from this call; add a type like '" + param + ": int'");
            info.paramTypes.set(index, VType.Error.INSTANCE);
        } else {
            info.paramTypes.set(index, arg);
        }
    }

    private VType checkInterpolated(AST.InterpolatedString expression, Scope scope) {
        for (AST.Expression part : expression.parts()) {
            VType type = checkExpression(part, scope);
            if (type == VType.Prim.VOID) {
                error(part.line(), "This doesn't return a value, so it can't go inside a string");
            }
        }
        return VType.Prim.STRING;
    }

    private Class<?> javaOwner(VType owner, int line, String member) {
        if (Types.isError(owner)) return null;
        if (Types.isNullable(owner)) {
            error(line, "Can't use '." + member + "' here because the value might be null; check it with '!= null' first");
            return null;
        }
        if (owner instanceof VType.JavaType java) return java.cls();
        if (owner == VType.Prim.STRING) return String.class;
        error(line, Types.describe(owner) + " has no member '" + member + "'");
        return null;
    }

    private VType structFieldType(VType.StructType struct, String name) {
        for (AnalyzedScript.FieldInfo field : structs.get(struct.name())) {
            if (field.name().equals(name)) return field.type();
        }
        return null;
    }

    private void forgetNullChecks(Scope scope, Scope visibleFrom) {
        if (visibleFrom == null || assignedInBodies.isEmpty()) return;
        for (Symbol symbol : scope.narrowedInView()) {
            if (!assignedInBodies.contains(symbol.name()) || !visibleFrom.canSee(symbol)) continue;
            VType outside = Scope.outsideType(symbol);
            if (outside != null && Types.isNullable(outside) && !Types.isNullable(scope.typeOf(symbol))) {
                scope.narrow(symbol, outside);
            }
        }
    }

    private NullChecks nullChecks(AST.Expression condition, Scope scope, int level) {
        if (level >= MAX_DEPTH) return NullChecks.NONE;
        switch (condition) {
            case AST.Binary binary when binary.operator() == TokenType.EQUALS || binary.operator() == TokenType.NOT_EQUALS -> {
                Symbol symbol = nullCheckedSymbol(binary, scope);
                if (symbol == null) return NullChecks.NONE;
                return binary.operator() == TokenType.NOT_EQUALS
                    ? new NullChecks(List.of(symbol), List.of())
                    : new NullChecks(List.of(), List.of(symbol));
            }
            case AST.Binary binary when binary.operator() == TokenType.AND -> {
                List<Symbol> whenTrue = new ArrayList<>(nullChecks(binary.left(), scope, level + 1).whenTrue());
                whenTrue.addAll(nullChecks(binary.right(), scope, level + 1).whenTrue());
                return new NullChecks(whenTrue, List.of());
            }
            case AST.Binary binary when binary.operator() == TokenType.OR -> {
                List<Symbol> whenFalse = new ArrayList<>(nullChecks(binary.left(), scope, level + 1).whenFalse());
                whenFalse.addAll(nullChecks(binary.right(), scope, level + 1).whenFalse());
                return new NullChecks(List.of(), whenFalse);
            }
            case AST.Unary unary when unary.operator() == TokenType.NOT -> {
                NullChecks inner = nullChecks(unary.operand(), scope, level + 1);
                return new NullChecks(inner.whenFalse(), inner.whenTrue());
            }
            default -> {
                return NullChecks.NONE;
            }
        }
    }

    private Symbol nullCheckedSymbol(AST.Binary binary, Scope scope) {
        AST.Expression other;
        if (isNullLiteral(binary.right())) other = binary.left();
        else if (isNullLiteral(binary.left())) other = binary.right();
        else return null;

        if (!(other instanceof AST.VariableReference reference)) return null;
        Symbol symbol = scope.lookup(reference.name());
        if (symbol == null || symbol.type() == null) return null;
        return Types.isNullable(scope.typeOf(symbol)) ? symbol : null;
    }

    private static boolean isNullLiteral(AST.Expression expression) {
        return expression instanceof AST.Literal literal && literal.token().type() == TokenType.NULL;
    }

    private boolean isDeclaredNullableCheck(AST.Binary binary) {
        AST.Expression other;
        if (isNullLiteral(binary.right())) other = binary.left();
        else if (isNullLiteral(binary.left())) other = binary.right();
        else return false;

        Symbol symbol = resolved.get(other);
        if (symbol == null) return false;
        VType declared = Scope.outsideType(symbol);
        return declared != null && Types.isNullable(declared);
    }

    private static boolean isZeroLiteral(AST.Expression expression) {
        if (!(expression instanceof AST.Literal literal) || (literal.token().type() != TokenType.INT_LIT && literal.token().type() != TokenType.LONG_LIT)) return false;
        return literal.token().lexeme().chars().allMatch(c -> c == '0');
    }

    private static void narrowAll(Scope scope, List<Symbol> symbols) {
        for (Symbol symbol : symbols) {
            if (symbol.type() != null) scope.narrow(symbol, Types.stripNullable(symbol.type()));
        }
    }

    private static boolean alwaysReturns(List<AST.Statement> statements, int level) {
        if (level >= MAX_DEPTH) return false;
        for (AST.Statement statement : statements) {
            if (statement instanceof AST.ReturnStatement) return true;
            if (statement instanceof AST.IfStatement branch
                && alwaysReturns(branch.thenBody(), level + 1)
                && alwaysReturns(branch.elseBody(), level + 1)) return true;
        }
        return false;
    }

    private boolean requireValue(VType type, int line) {
        if (type == VType.Prim.VOID) {
            error(line, "This doesn't return a value");
            return false;
        }
        return true;
    }

    private boolean requireNumeric(VType type, int line, String what) {
        if (Types.isError(type)) return false;
        if (Types.isNullable(type)) {
            error(line, what + " needs a number, but this might be null; check it with '!= null' first");
            return false;
        }
        if (!Types.isNumeric(type)) {
            error(line, what + " needs a number, not " + Types.describe(type));
            return false;
        }
        return true;
    }

    private void requireBool(VType type, int line, String what) {
        if (Types.isError(type) || type == VType.Prim.BOOL) return;
        if (Types.isNullable(type)) {
            error(line, what + " might be null; check it with '!= null' first");
        } else {
            error(line, what + " must be a bool, not " + Types.describe(type));
        }
    }

    private VType resolveType(AST.TypeRef ref, int line) {
        if (ref == null) return null;

        if (ref.name().equals("list")) {
            if (ref.element() == null) {
                error(line, "Write the item type of the list, like list<int>");
                return VType.Error.INSTANCE;
            }
            VType element = resolveType(ref.element(), line);
            if (!supportedListItem(element, line)) element = VType.Error.INSTANCE;
            VType list = new VType.ListType(element);
            return ref.nullable() ? Types.makeNullable(list) : list;
        }

        VType base = switch (ref.name()) {
            case "int" -> VType.Prim.INT;
            case "long" -> VType.Prim.LONG;
            case "float" -> VType.Prim.FLOAT;
            case "double" -> VType.Prim.DOUBLE;
            case "string" -> VType.Prim.STRING;
            case "bool" -> VType.Prim.BOOL;
            default -> {
                if (structs.containsKey(ref.name())) yield new VType.StructType(ref.name());
                if (typeAliases.containsKey(ref.name())) yield new VType.JavaType(typeAliases.get(ref.name()));
                var java = javaTypes.resolve(ref.name());
                if (java.isPresent()) yield Types.fromJava(java.get());
                error(line, "Unknown type '" + ref.name() + "'");
                yield VType.Error.INSTANCE;
            }
        };
        return ref.nullable() ? Types.makeNullable(base) : base;
    }

    private boolean supportedListItem(VType element, int line) {
        if (element instanceof VType.Nullable nullable && (Types.isNumeric(nullable.inner()) || nullable.inner() == VType.Prim.BOOL)) {
            error(line, "Lists can't hold " + Types.describe(element) + " yet; use " + Types.describe(nullable.inner()) + " instead");
            return false;
        }
        return true;
    }

    private static boolean isEmptyList(VType type) {
        return type instanceof VType.ListType list && list.element() == null;
    }

    private VType fitListLiteral(AST.Expression expression, VType value, VType target) {
        if (!(expression instanceof AST.ListLiteral literal) || target == null) return value;
        if (!(Types.stripNullable(target) instanceof VType.ListType list) || list.element() == null) return value;
        for (AST.Expression element : literal.elements()) {
            VType type = types.get(element);
            if (type == null || !Types.isAssignable(list.element(), type)) return value;
        }
        types.put(expression, list);
        return list;
    }

    private VType checkListLiteral(AST.ListLiteral expression, Scope scope) {
        VType element = null;
        boolean ok = true;
        for (AST.Expression item : expression.elements()) {
            VType type = checkExpression(item, scope);
            if (!requireValue(type, item.line()) || Types.isError(type)) {
                ok = false;
                continue;
            }
            if (!ok) continue;
            VType merged = unify(element, type);
            if (merged == null) {
                error(item.line(), "List items must all be the same type, but this list has " + Types.describe(element) + " and " + Types.describe(type));
                ok = false;
            } else {
                element = merged;
            }
        }
        if (!ok) return VType.Error.INSTANCE;
        if (element == VType.Prim.NULL) {
            error(expression.line(), "Can't tell the item type from null; add a type like 'local x: list<string?> = [null]'");
            return VType.Error.INSTANCE;
        }
        if (element != null && !supportedListItem(element, expression.line())) return VType.Error.INSTANCE;
        return new VType.ListType(element);
    }

    private VType checkListCall(VType.ListType list, String name, List<VType> args, int line) {
        VType element = list.element();
        if (element == null) {
            error(line, "This list has no item type yet; give it one like 'local x: list<int> = []'");
            return VType.Error.INSTANCE;
        }
        int expected = switch (name) {
            case "size", "isEmpty", "clear" -> 0;
            case "add", "remove", "contains", "indexOf", "get", "removeAt" -> 1;
            case "set" -> 2;
            default -> -1;
        };
        if (expected < 0) {
            error(line, Types.describe(list) + " has no method '" + name + "'; lists have add, remove, removeAt, contains, indexOf, get, set, size, isEmpty and clear");
            return VType.Error.INSTANCE;
        }
        if (args.size() != expected) {
            error(line, "'" + name + "' takes " + expected + " argument(s) but got " + args.size());
            return VType.Error.INSTANCE;
        }

        boolean indexed = name.equals("get") || name.equals("removeAt") || name.equals("set");
        if (indexed && !Types.isError(args.get(0)) && args.get(0) != VType.Prim.INT) {
            error(line, "The index for '" + name + "' must be an int, not " + Types.describe(args.get(0)));
        }
        int itemIndex = name.equals("set") ? 1 : 0;
        if (!indexed || name.equals("set")) {
            VType item = args.size() > itemIndex ? args.get(itemIndex) : null;
            if (item != null && !Types.isAssignable(element, item)) {
                error(line, "Can't put " + Types.describe(item) + " into " + withArticle(list));
            }
        }

        return switch (name) {
            case "size", "indexOf" -> VType.Prim.INT;
            case "isEmpty", "remove", "contains" -> VType.Prim.BOOL;
            case "get", "removeAt" -> element;
            default -> VType.Prim.VOID;
        };
    }

    private void checkForEach(AST.ForEachStatement statement, Scope scope) {
        int line = statement.line();
        VType iterable = checkExpression(statement.iterable(), scope);
        VType element = VType.Error.INSTANCE;
        if (!Types.isError(iterable)) {
            if (Types.isNullable(iterable)) {
                error(line, "This list might be null; check it with '!= null' first");
            } else if (iterable instanceof VType.ListType list && list.element() != null) {
                element = list.element();
            } else if (isEmptyList(iterable)) {
                error(line, "Can't loop over an empty list with no item type");
            } else {
                error(line, "Can only loop over a list, not " + Types.describe(iterable));
            }
        }

        List<Symbol> changed = changedByLoop(null, statement.body(), scope);
        Scope bodyScope = new Scope(enterLoop(changed, scope));
        Symbol variable = new Symbol(statement.variable(), element, Symbol.Kind.LOOP, line);
        bodyScope.declare(variable);
        declarations.put(statement, variable);
        checkLoopBody(statement.body(), bodyScope);

        leaveLoop(changed, scope);
    }

    private static String withArticle(VType type) {
        String name = Types.describe(type);
        return ("aeiou".indexOf(Character.toLowerCase(name.charAt(0))) >= 0 ? "an " : "a ") + name;
    }

    private static String capitalize(String text) {
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    private void error(int line, String message) {
        diagnostics.add(new Diagnostic(line, message));
    }

    private boolean isCapturable(Symbol symbol) {
        boolean variable = switch(symbol.kind()) {
            case LOCAL, PARAM, EVENT_PARAM, LOOP -> true;
            case FUNCTION, GLOBAL -> false;
        };
        return variable && !scriptScope.canSee(symbol);
    }

    private void noteCapture(Symbol symbol) {
        if (delayFrames.isEmpty() || !isCapturable(symbol)) return;

        for (DelayFrame frame : delayFrames) {
            if (frame.bodyScope().parent().canSee(symbol)) {
                frame.captures().add(symbol);
            }
        }
    }

    private VType inferJavaReturnType(Method method, List<VType> argTypes, List<AST.Expression> argExpressions) {
        Type genericReturn = method.getGenericReturnType();
        if (!(genericReturn instanceof TypeVariable<?> var)) return Types.fromJava(method.getReturnType());

        int paramIndex = -1;
        for (int i = 0; i < method.getGenericParameterTypes().length; i++) {
            if (containsTypeVariable(method.getGenericParameterTypes()[i], var)) {
                paramIndex = i;
                break;
            }
        }
        if (paramIndex < 0 || paramIndex >= argExpressions.size()) return Types.fromJava(method.getReturnType());

        Field field = javaFields.get(argExpressions.get(paramIndex));
        if (field == null) return Types.fromJava(method.getReturnType());

        Type genericType = field.getGenericType();
        if (genericType instanceof ParameterizedType pt) {
            Type firstArg = pt.getActualTypeArguments()[0];
            if (firstArg instanceof Class<?> cls) return Types.fromJava(cls);
        }
        return Types.fromJava(method.getReturnType());
    }

    private static boolean containsTypeVariable(Type type, TypeVariable<?> target) {
        if (type.equals(target)) return true;
        if (type instanceof ParameterizedType pt) {
            for (Type arg : pt.getActualTypeArguments()) {
                if (containsTypeVariable(arg, target)) return true;
            }
        }
        return false;
    }

    private boolean isGlobalName(AST.Expression target, Scope scope) {
        if (!(target instanceof AST.VariableReference ref)) return false;
        Symbol symbol = scope.lookup(ref.name());
        return symbol != null && symbol.kind() == Symbol.Kind.GLOBAL;
    }
}
