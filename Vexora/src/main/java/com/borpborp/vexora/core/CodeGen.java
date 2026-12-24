package com.borpborp.vexora.core;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;

import com.borpborp.vexora.analysis.AnalyzedScript;
import com.borpborp.vexora.analysis.Symbol;
import com.borpborp.vexora.analysis.Types;
import com.borpborp.vexora.analysis.VType;
import com.borpborp.vexora.analysis.VType.*;
import com.borpborp.vexora.core.AST.*;
import com.borpborp.vexora.core.Lexer.TokenType;
import com.borpborp.vexora.storage.ScriptStorage;

import static org.objectweb.asm.Opcodes.*;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class CodeGen {
    private final AnalyzedScript analyzed;
    private final Map<String, Integer> slots = new HashMap<>();
    private VType currentReturn;
    private int nextSlot;
    private final Map<String, FunctionType> functionSignatures = new HashMap<>();
    private final Set<Symbol> fieldSymbols = Collections.newSetFromMap(new IdentityHashMap<>());
    private record PendingDelay(String methodName, List<Symbol> captured, DelayStatement statement) {}
    private final List<PendingDelay> pendingDelays = new ArrayList<>();
    private int delayCounter;
    private final Deque<Label[]> loopLabels = new ArrayDeque<>();
    private final Map<String, byte[]> structClasses = new LinkedHashMap<>();

    private final String scriptName;

    public CodeGen(AnalyzedScript analyzed, String scriptName) {
        this.analyzed = analyzed;
        this.scriptName = scriptName;
    }

    private String typeOf(VType t) {
        if (t == VType.Prim.INT)
            return "I";
        if (t == VType.Prim.LONG)
            return "J";
        if (t == VType.Prim.FLOAT)
            return "F";
        if (t == VType.Prim.DOUBLE)
            return "D";
        if (t == VType.Prim.BOOL)
            return "Z";
        if (t == VType.Prim.VOID)
            return "V";
        if (t == VType.Prim.STRING)
            return "Ljava/lang/String;";
        if (t instanceof VType.JavaType j)
            return "L" + j.cls().getName().replace('.', '/') + ";";
        if (t instanceof VType.ListType)
            return "Ljava/util/List;";
        if (t instanceof VType.StructType s)
            return "L" + structClass(s.name()) + ";";
        if (t instanceof VType.Nullable n)
            return typeOf(n.inner()); // nullable primitives: sort out later
        throw new IllegalStateException("Can't make a descriptor for " + t);
    }

    public Map<String, byte[]> structClasses() {
        return structClasses;
    }

    private String structClass(String name) {
        return scriptName + "$" + name;
    }

    private VType structFieldType(VType.StructType struct, String name) {
        for (AnalyzedScript.FieldInfo field : analyzed.structs().get(struct.name())) {
            if (field.name().equals(name)) return field.type();
        }
        throw new IllegalStateException("No field '" + name + "' in " + struct.name());
    }

    private String descriptorOf(VType.FunctionType f) {
        StringBuilder sb = new StringBuilder("(");
        for (VType p : f.params())
            sb.append(typeOf(p));
        sb.append(")");
        sb.append(typeOf(f.returnType()));
        return sb.toString();
    }

    public byte[] generate() {
        emitStructClasses();
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL, scriptName, null, "java/lang/Object", null);
        cw.visitField(ACC_PUBLIC | ACC_STATIC, "$plugin", "Lorg/bukkit/plugin/Plugin;", null, null).visitEnd();
        cw.visitField(ACC_PUBLIC | ACC_STATIC, "$owner", "Ljava/lang/String;", null, null).visitEnd();
        cw.visitField(ACC_PUBLIC | ACC_STATIC, "$storage", "Lcom/borpborp/vexora/storage/ScriptStorage;", null, null).visitEnd();

        for (Statement st : analyzed.script().topLevel()) {
            if (st instanceof LocalDeclaration d) {
                Symbol sym = analyzed.declarations().get(d);
                fieldSymbols.add(sym);
                cw.visitField(ACC_PUBLIC | ACC_STATIC, d.name(), typeOf(sym.type()), null, null).visitEnd();
            }
        }

        for (FunctionDeclaration fn : analyzed.script().functions()) {
            functionSignatures.put(fn.name(), analyzed.functionTypes().get(fn));
        }

        for (AST.FunctionDeclaration fn : analyzed.script().functions()) {
            FunctionType type = analyzed.functionTypes().get(fn);
            currentReturn = type.returnType();
            String descriptor = descriptorOf(type);

            MethodVisitor mv = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, fn.name(), descriptor, null, null);

            mv.visitCode();
            slots.clear();
            nextSlot = 0;
            for (int i = 0; i < fn.parameters().size(); i++) {
                slots.put(fn.parameters().get(i).name(), nextSlot);
                VType paramType = type.params().get(i);
                nextSlot += (paramType == VType.Prim.LONG || paramType == VType.Prim.DOUBLE) ? 2 : 1;
            }

            for (Statement s : fn.functionBody()) {
                emitStatement(s, mv);
            }

            if (type.returnType() == VType.Prim.VOID) {
                mv.visitInsn(RETURN);
            }

            try {
                mv.visitMaxs(0, 0);
            } catch (RuntimeException e) {
                throw new IllegalStateException("Couldn't work out the stack for function '" + fn.name() + "'", e);
            }
            mv.visitEnd();
        }

        MethodVisitor init = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "$init", "()V", null, null);
        init.visitCode();
        init.visitMethodInsn(INVOKESTATIC, "com/borpborp/vexora/core/LoopGuard", "prepare", "()V", false);
        currentReturn = VType.Prim.VOID;
        slots.clear();
        nextSlot = 0;

        for (Statement st : analyzed.script().topLevel()) {
            emitStatement(st, init);
        }

        init.visitInsn(RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        for (int i = 0; i < analyzed.script().handlers().size(); i++) {
            ScriptEventHandler h = analyzed.script().handlers().get(i);
            String methodName = "$handler" + i;
            Class<?> eventClass = analyzed.events().get(h);

            MethodVisitor hm = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, methodName,
                    "(L" + Type.getInternalName(eventClass) + ";)V", null, null);
            hm.visitCode();
            hm.visitMethodInsn(INVOKESTATIC, "com/borpborp/vexora/core/LoopGuard", "prepare", "()V", false);

            currentReturn = VType.Prim.VOID;
            slots.clear();
            nextSlot = 1;

            List<Method> getters = analyzed.eventParams().get(h);
            for (int p = 0; p < h.parameters().size(); p++) {
                String paramName = h.parameters().get(p).name();
                Method getter = getters.get(p);

                if (getter == null) {
                    slots.put(paramName, 0);
                } else {
                    hm.visitVarInsn(ALOAD, 0);
                    invokeJava(getter, hm);
                    VType paramType = Types.fromJava(getter.getReturnType());
                    hm.visitVarInsn(ISTORE + offset(paramType), nextSlot);
                    slots.put(paramName, nextSlot);
                    nextSlot += (paramType == VType.Prim.LONG || paramType == VType.Prim.DOUBLE) ? 2 : 1;
                }
            }

            for (Statement st : h.body()) {
                emitStatement(st, hm);
            }

            hm.visitInsn(RETURN);
            hm.visitMaxs(0, 0);
            hm.visitEnd();
        }

        for (int i = 0; i < pendingDelays.size(); i++) {
            emitDelayMethod(cw, pendingDelays.get(i));
        }

        cw.visitEnd();
        return cw.toByteArray();
    }

    private void emitStatement(Statement s, MethodVisitor mv) {
        if (s instanceof ReturnStatement r) {
            if (r.value() == null) {
                mv.visitInsn(RETURN);
                return;
            }
            emitValue(r.value(), currentReturn, mv);
            mv.visitInsn(IRETURN + offset(currentReturn));
        } else if (s instanceof LocalDeclaration d) {
            Symbol sym = analyzed.declarations().get(d);
            VType declaredType = analyzed.declarations().get(d).type();

            if (fieldSymbols.contains(sym)) {
                if (d.initializer() != null) {
                    emitValue(d.initializer(), declaredType, mv);
                    mv.visitFieldInsn(PUTSTATIC, scriptName, d.name(), typeOf(declaredType));
                }
            } else {
                slots.put(d.name(), nextSlot);
                int slot = nextSlot;
                nextSlot += (declaredType == VType.Prim.LONG || declaredType == VType.Prim.DOUBLE) ? 2 : 1;

                if (d.initializer() != null) {
                    emitValue(d.initializer(), declaredType, mv);
                    mv.visitVarInsn(ISTORE + offset(declaredType), slot);
                } else if (declaredType != null) {
                    emitDefault(declaredType, mv);
                    mv.visitVarInsn(ISTORE + offset(declaredType), slot);
                }
            }
        } else if (s instanceof AssignStatement a) {
            if (a.target() instanceof VariableReference target) {
                Symbol sym = analyzed.resolved().get(target);
                VType varType = analyzed.types().get(target);

                if (fieldSymbols.contains(sym)) {
                    emitValue(a.value(), varType, mv);
                    mv.visitFieldInsn(PUTSTATIC, scriptName, target.name(), typeOf(sym.type()));
                    return;
                }

                emitValue(a.value(), varType, mv);
                mv.visitVarInsn(ISTORE + offset(varType), slots.get(target.name()));
            } else if (a.target() instanceof MemberAccess member && analyzed.types().get(member.target()) instanceof VType.StructType struct) {
                VType field = structFieldType(struct, member.memberName());
                emitExpression(member.target(), mv);
                emitValue(a.value(), field, mv);
                mv.visitFieldInsn(PUTFIELD, structClass(struct.name()), member.memberName(), typeOf(field));
             } else if (a.target() instanceof MemberAccess member) {
                Method setter = analyzed.javaMembers().get(member);

                emitExpression(member.target(), mv);
                emitValue(a.value(), Types.fromJava(setter.getParameterTypes()[0]), mv);
                invokeJava(setter, mv);

                VType result = Types.fromJava(setter.getReturnType());
                switch (result) {
                    case VType.Prim.VOID -> {}
                    case VType.Prim.LONG, VType.Prim.DOUBLE -> mv.visitInsn(POP2);
                    default -> mv.visitInsn(POP);
                }
            } else {
                throw new UnsupportedOperationException("assignment to " + a.target().getClass().getSimpleName());
            }
        } else if (s instanceof IfStatement i) {
            Label elseLabel = new Label();
            Label endLabel = new Label();

            emitExpression(i.condition(), mv);
            mv.visitJumpInsn(IFEQ, elseLabel);

            emitBlock(i.thenBody(), mv);
            mv.visitJumpInsn(GOTO, endLabel);

            mv.visitLabel(elseLabel);
            emitBlock(i.elseBody(), mv);
            mv.visitLabel(endLabel);
        } else if (s instanceof WhileStatement w) {
            Label top = new Label();
            Label exit = new Label();
            mv.visitLabel(top);
            emitLoopGuard(w.line(), mv);
            emitExpression(w.condition(), mv);
            mv.visitJumpInsn(IFEQ, exit);
            emitLoopBody(w.body(), exit, top, mv);
            mv.visitJumpInsn(GOTO, top);
            mv.visitLabel(exit);
        } else if (s instanceof ForStatement f) {
            Map<String, Integer> saved = new HashMap<>(slots);
            VType type = analyzed.declarations().get(f).type();
            if (type == VType.Prim.INT || type == VType.Prim.LONG) {
                emitCountedFor(f, type, mv);
            } else {
                emitDecimalFor(f, type, mv);
            }
            slots.clear();
            slots.putAll(saved);
        } else if (s instanceof ForEachStatement f) {
            Map<String, Integer> saved = new HashMap<>(slots);
            emitForEach(f, mv);
            slots.clear();
            slots.putAll(saved);
        } else if (s instanceof BreakStatement) {
            mv.visitJumpInsn(GOTO, loopLabels.peek()[0]);
        } else if (s instanceof ContinueStatement) {
            mv.visitJumpInsn(GOTO, loopLabels.peek()[1]);
        } else if (s instanceof ExpressionStatement es) {
            emitExpression(es.expression(), mv);
            VType type = analyzed.types().get(es.expression());

            switch (type) {
                case VType.Prim.VOID -> {
                }
                case VType.Prim.LONG, VType.Prim.DOUBLE -> mv.visitInsn(POP2);
                default -> mv.visitInsn(POP);
            }
        } else if (s instanceof DelayStatement d) {
            List<Symbol> captured = analyzed.delayCaptures().get(d);
            String name = "$delay" + delayCounter++;
            pendingDelays.add(new PendingDelay(name, captured, d));

            StringBuilder params = new StringBuilder("(");
            for (Symbol c : captured) params.append(typeOf(c.type()));
            params.append(")");

            mv.visitMethodInsn(INVOKESTATIC, "org/bukkit/Bukkit", "getScheduler", "()Lorg/bukkit/scheduler/BukkitScheduler;", false);
            mv.visitFieldInsn(GETSTATIC, scriptName, "$plugin", "Lorg/bukkit/plugin/Plugin;");

            for (Symbol c : captured) {
                mv.visitVarInsn(ILOAD + offset(c.type()), slots.get(c.name()));
            }

            Handle bootstrap = new Handle(H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory", "metafactory",
                    "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                    + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
                    + "Ljava/lang/invoke/CallSite;", false);
            mv.visitInvokeDynamicInsn("run", params + "Ljava/lang/Runnable;", bootstrap,
                    Type.getMethodType("()V"),
                    new Handle(H_INVOKESTATIC, scriptName, name, params + "V", false),
                    Type.getMethodType("()V"));

            emitValue(d.duration(), VType.Prim.LONG, mv);
            mv.visitLdcInsn(50L);
            mv.visitInsn(LDIV);

            mv.visitMethodInsn(INVOKEINTERFACE, "org/bukkit/scheduler/BukkitScheduler", "runTaskLater",
                    "(Lorg/bukkit/plugin/Plugin;Ljava/lang/Runnable;J)Lorg/bukkit/scheduler/BukkitTask;", true);
            mv.visitFieldInsn(GETSTATIC, scriptName, "$owner", "Ljava/lang/String;");
            mv.visitMethodInsn(INVOKESTATIC, "com/borpborp/vexora/core/ScriptTasks", "track","(Lorg/bukkit/scheduler/BukkitTask;Ljava/lang/String;)V", false);
        } else throw new UnsupportedOperationException(s.getClass().getSimpleName());
    }

    private void emitBlock(List<Statement> body, MethodVisitor mv) {
        Map<String, Integer> saved = new HashMap<>(slots);
        for (Statement st : body) {
            emitStatement(st, mv);
        }
        slots.clear();
        slots.putAll(saved);
    }

    private void emitLoopBody(List<Statement> body, Label exit, Label next, MethodVisitor mv) {
        loopLabels.push(new Label[] { exit, next });
        emitBlock(body, mv);
        loopLabels.pop();
    }

    private void box(VType type, MethodVisitor mv) {
        switch (type) {
            case VType.Prim.INT -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
            case VType.Prim.LONG -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false);
            case VType.Prim.FLOAT -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
            case VType.Prim.DOUBLE -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
            case VType.Prim.BOOL -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false);
            default -> {}
        }
    }

    private void unbox(VType type, MethodVisitor mv) {
        VType plain = Types.stripNullable(type);
        switch (plain) {
            case VType.Prim.INT -> unboxTo("java/lang/Integer", "intValue", "()I", mv);
            case VType.Prim.LONG -> unboxTo("java/lang/Long", "longValue", "()J", mv);
            case VType.Prim.FLOAT -> unboxTo("java/lang/Float", "floatValue", "()F", mv);
            case VType.Prim.DOUBLE -> unboxTo("java/lang/Double", "doubleValue", "()D", mv);
            case VType.Prim.BOOL -> unboxTo("java/lang/Boolean", "booleanValue", "()Z", mv);
            case VType.Prim.STRING -> mv.visitTypeInsn(CHECKCAST, "java/lang/String");
            case VType.JavaType java -> mv.visitTypeInsn(CHECKCAST, Type.getInternalName(java.cls()));
            case VType.StructType struct -> mv.visitTypeInsn(CHECKCAST, structClass(struct.name()));
            //case VType.ListType list -> mv.visitTypeInsn(CHECKCAST, "java/util/List"); UNUSED
            default -> {}
        }
    }

    private void unboxTo(String owner, String method, String descriptor, MethodVisitor mv) {
        mv.visitTypeInsn(CHECKCAST, owner);
        mv.visitMethodInsn(INVOKEVIRTUAL, owner, method, descriptor, false);
    }

    private void emitItem(Expression e, VType element, MethodVisitor mv) {
        emitValue(e, element, mv);
        box(element, mv);
    }

    private void emitListLiteral(ListLiteral literal, MethodVisitor mv) {
        VType element = ((VType.ListType) analyzed.types().get(literal)).element();
        mv.visitTypeInsn(NEW, "java/util/ArrayList");
        mv.visitInsn(DUP);
        mv.visitLdcInsn(Math.max(literal.elements().size(), 4));
        mv.visitMethodInsn(INVOKESPECIAL, "java/util/ArrayList", "<init>", "(I)V", false);
        for (Expression item : literal.elements()) {
            mv.visitInsn(DUP);
            emitItem(item, element, mv);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "add", "(Ljava/lang/Object;)Z", true);
            mv.visitInsn(POP);
        }
    }

    private void emitListCall(VType.ListType list, String name, List<Expression> args, MethodVisitor mv) {
        VType element = list.element();
        switch (name) {
            case "add" -> {
                emitItem(args.get(0), element, mv);
                mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "add", "(Ljava/lang/Object;)Z", true);
                mv.visitInsn(POP);
            }
            case "remove" -> {
                emitItem(args.get(0), element, mv);
                mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "remove", "(Ljava/lang/Object;)Z", true);
            }
            case "contains" -> {
                emitItem(args.get(0), element, mv);
                mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "contains", "(Ljava/lang/Object;)Z", true);
            }
            case "indexOf" -> {
                emitItem(args.get(0), element, mv);
                mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "indexOf", "(Ljava/lang/Object;)I", true);
            }
            case "get" -> {
                emitExpression(args.get(0), mv);
                mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "get", "(I)Ljava/lang/Object;", true);
                unbox(element, mv);
            }
            case "removeAt" -> {
                emitExpression(args.get(0), mv);
                mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "remove", "(I)Ljava/lang/Object;", true);
                unbox(element, mv);
            }
            case "set" -> {
                emitExpression(args.get(0), mv);
                emitItem(args.get(1), element, mv);
                mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "set", "(ILjava/lang/Object;)Ljava/lang/Object;", true);
                mv.visitInsn(POP);
            }
            case "size" -> mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "size", "()I", true);
            case "isEmpty" -> mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "isEmpty", "()Z", true);
            case "clear" -> mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "clear", "()V", true);
            default -> throw new IllegalStateException("Unknown list method " + name);
        }
    }

    private void emitForEach(ForEachStatement f, MethodVisitor mv) {
        VType element = analyzed.declarations().get(f).type();
        int snapshot = allocate(VType.Prim.STRING);
        int index = allocate(VType.Prim.INT);
        int size = allocate(VType.Prim.INT);

        mv.visitTypeInsn(NEW, "java/util/ArrayList");
        mv.visitInsn(DUP);
        emitExpression(f.iterable(), mv);
        mv.visitMethodInsn(INVOKESPECIAL, "java/util/ArrayList", "<init>", "(Ljava/util/Collection;)V", false);
        mv.visitVarInsn(ASTORE, snapshot);
        mv.visitVarInsn(ALOAD, snapshot);
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "size", "()I", true);
        mv.visitVarInsn(ISTORE, size);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, index);

        int variable = allocate(element);
        slots.put(f.variable(), variable);

        Label top = new Label();
        Label next = new Label();
        Label exit = new Label();

        mv.visitLabel(top);
        emitLoopGuard(f.line(), mv);
        mv.visitVarInsn(ILOAD, index);
        mv.visitVarInsn(ILOAD, size);
        mv.visitJumpInsn(IF_ICMPGE, exit);
        mv.visitVarInsn(ALOAD, snapshot);
        mv.visitVarInsn(ILOAD, index);
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "get", "(I)Ljava/lang/Object;", true);
        unbox(element, mv);
        mv.visitVarInsn(ISTORE + offset(element), variable);

        emitLoopBody(f.body(), exit, next, mv);

        mv.visitLabel(next);
        mv.visitIincInsn(index, 1);
        mv.visitJumpInsn(GOTO, top);
        mv.visitLabel(exit);
    }

    private void emitLoopGuard(int line, MethodVisitor mv) {
        mv.visitLdcInsn(analyzed.script().name());
        mv.visitLdcInsn(line);
        mv.visitMethodInsn(INVOKESTATIC, "com/borpborp/vexora/core/LoopGuard", "check", "(Ljava/lang/String;I)V", false);
    }

    private void emitDefault(VType type, MethodVisitor mv) {
        switch (offset(type)) {
            case 0 -> mv.visitInsn(ICONST_0);
            case 1 -> mv.visitInsn(LCONST_0);
            case 2 -> mv.visitInsn(FCONST_0);
            case 3 -> mv.visitInsn(DCONST_0);
            default -> mv.visitInsn(ACONST_NULL);
        }
    }

    private int allocate(VType type) {
        int slot = nextSlot;
        nextSlot += (type == VType.Prim.LONG || type == VType.Prim.DOUBLE) ? 2 : 1;
        return slot;
    }

    private void emitAsLong(Expression e, VType loopType, MethodVisitor mv) {
        emitValue(e, loopType, mv);
        if (loopType == VType.Prim.INT) mv.visitInsn(I2L);
    }

    private void emitCountedFor(ForStatement f, VType type, MethodVisitor mv) {
        int current = allocate(VType.Prim.LONG);
        int remaining = allocate(VType.Prim.LONG);
        int step = allocate(VType.Prim.LONG);

        emitAsLong(f.start(), type, mv);
        mv.visitVarInsn(LSTORE, current);
        emitAsLong(f.end(), type, mv);
        mv.visitVarInsn(LSTORE, remaining);
        if (f.step() == null) {
            mv.visitInsn(LCONST_1);
        } else {
            emitAsLong(f.step(), type, mv);
        }
        mv.visitVarInsn(LSTORE, step);

        Label exit = new Label();
        Label negative = new Label();
        Label top = new Label();
        Label next = new Label();

        mv.visitVarInsn(LLOAD, step);
        mv.visitInsn(LCONST_0);
        mv.visitInsn(LCMP);
        mv.visitJumpInsn(IFEQ, exit);
        mv.visitVarInsn(LLOAD, step);
        mv.visitInsn(LCONST_0);
        mv.visitInsn(LCMP);
        mv.visitJumpInsn(IFLT, negative);

        mv.visitVarInsn(LLOAD, current);
        mv.visitVarInsn(LLOAD, remaining);
        mv.visitInsn(LCMP);
        mv.visitJumpInsn(IFGT, exit);
        mv.visitVarInsn(LLOAD, remaining);
        mv.visitVarInsn(LLOAD, current);
        mv.visitInsn(LSUB);
        mv.visitVarInsn(LLOAD, step);
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Long", "divideUnsigned", "(JJ)J", false);
        mv.visitVarInsn(LSTORE, remaining);
        mv.visitJumpInsn(GOTO, top);

        mv.visitLabel(negative);
        mv.visitVarInsn(LLOAD, current);
        mv.visitVarInsn(LLOAD, remaining);
        mv.visitInsn(LCMP);
        mv.visitJumpInsn(IFLT, exit);
        mv.visitVarInsn(LLOAD, current);
        mv.visitVarInsn(LLOAD, remaining);
        mv.visitInsn(LSUB);
        mv.visitVarInsn(LLOAD, step);
        mv.visitInsn(LNEG);
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Long", "divideUnsigned", "(JJ)J", false);
        mv.visitVarInsn(LSTORE, remaining);

        int variable = allocate(type);
        slots.put(f.variable(), variable);

        mv.visitLabel(top);
        emitLoopGuard(f.line(), mv);
        mv.visitVarInsn(LLOAD, current);
        if (type == VType.Prim.INT) {
            mv.visitInsn(L2I);
            mv.visitVarInsn(ISTORE, variable);
        } else {
            mv.visitVarInsn(LSTORE, variable);
        }

        emitLoopBody(f.body(), exit, next, mv);

        mv.visitLabel(next);
        mv.visitVarInsn(LLOAD, remaining);
        mv.visitInsn(LCONST_0);
        mv.visitInsn(LCMP);
        mv.visitJumpInsn(IFEQ, exit);
        mv.visitVarInsn(LLOAD, remaining);
        mv.visitInsn(LCONST_1);
        mv.visitInsn(LSUB);
        mv.visitVarInsn(LSTORE, remaining);
        mv.visitVarInsn(LLOAD, current);
        mv.visitVarInsn(LLOAD, step);
        mv.visitInsn(LADD);
        mv.visitVarInsn(LSTORE, current);
        mv.visitJumpInsn(GOTO, top);
        mv.visitLabel(exit);
    }

    private void emitDecimalFor(ForStatement f, VType type, MethodVisitor mv) {
        boolean isFloat = type == VType.Prim.FLOAT;
        int load = isFloat ? FLOAD : DLOAD;
        int store = isFloat ? FSTORE : DSTORE;
        int compareG = isFloat ? FCMPG : DCMPG;
        int compareL = isFloat ? FCMPL : DCMPL;
        int zero = isFloat ? FCONST_0 : DCONST_0;

        int variable = allocate(type);
        int end = allocate(type);
        int step = allocate(type);

        emitValue(f.start(), type, mv);
        mv.visitVarInsn(store, variable);
        emitValue(f.end(), type, mv);
        mv.visitVarInsn(store, end);
        if (f.step() == null) {
            mv.visitInsn(isFloat ? FCONST_1 : DCONST_1);
        } else {
            emitValue(f.step(), type, mv);
        }
        mv.visitVarInsn(store, step);
        slots.put(f.variable(), variable);

        Label top = new Label();
        Label notPositive = new Label();
        Label body = new Label();
        Label next = new Label();
        Label exit = new Label();

        mv.visitLabel(top);
        emitLoopGuard(f.line(), mv);
        mv.visitVarInsn(load, step);
        mv.visitInsn(zero);
        mv.visitInsn(compareL);
        mv.visitJumpInsn(IFLE, notPositive);
        mv.visitVarInsn(load, variable);
        mv.visitVarInsn(load, end);
        mv.visitInsn(compareG);
        mv.visitJumpInsn(IFGT, exit);
        mv.visitJumpInsn(GOTO, body);

        mv.visitLabel(notPositive);
        mv.visitVarInsn(load, step);
        mv.visitInsn(zero);
        mv.visitInsn(compareG);
        mv.visitJumpInsn(IFGE, exit);
        mv.visitVarInsn(load, variable);
        mv.visitVarInsn(load, end);
        mv.visitInsn(compareL);
        mv.visitJumpInsn(IFLT, exit);

        mv.visitLabel(body);
        emitLoopBody(f.body(), exit, next, mv);

        mv.visitLabel(next);
        mv.visitVarInsn(load, variable);
        mv.visitVarInsn(load, step);
        mv.visitInsn(isFloat ? FADD : DADD);
        mv.visitVarInsn(store, variable);
        mv.visitJumpInsn(GOTO, top);
        mv.visitLabel(exit);
    }

    private void emitExpression(Expression e, MethodVisitor mv) {
        if (e instanceof VariableReference v) {
            Symbol analyzerSymbol = analyzed.resolved().get(v);

            if (analyzerSymbol != null && analyzerSymbol.kind() == Symbol.Kind.GLOBAL) {
                if (analyzerSymbol.type() instanceof VType.JavaType jt && jt.cls() == ScriptStorage.class) {
                    mv.visitFieldInsn(GETSTATIC, scriptName, "$storage",
                        "Lcom/borpborp/vexora/storage/ScriptStorage;");
                } else {
                    mv.visitMethodInsn(INVOKESTATIC, "org/bukkit/Bukkit", "getServer", "()Lorg/bukkit/Server;", false);
                }
                return;
            }

            if (analyzerSymbol != null && fieldSymbols.contains(analyzerSymbol)) {
                mv.visitFieldInsn(GETSTATIC, scriptName, v.name(), typeOf(analyzerSymbol.type()));
                return;
            }

            mv.visitVarInsn(ILOAD + offset(analyzed.types().get(v)), slots.get(v.name()));
        } else if (e instanceof Binary b) {
            switch (b.operator()) {
                case AND, OR -> {
                    emitLogical(b, mv);
                    return;
                }
                case LESS_THAN, GREATER_THAN, LESS_THAN_EQUALS, GREATER_THAN_EQUALS, EQUALS, NOT_EQUALS -> {
                    emitComparison(b, mv);
                    return;
                }
                default -> {
                }
            }

            emitValue(b.left(), analyzed.types().get(b), mv);
            emitValue(b.right(), analyzed.types().get(b), mv);
            int base = switch (b.operator()) {
                case PLUS -> IADD;
                case MINUS -> ISUB;
                case STAR -> IMUL;
                case SLASH -> IDIV;
                default -> throw new UnsupportedOperationException("operator " + b.operator());
            };
            mv.visitInsn(base + offset(analyzed.types().get(b)));
        } else if (e instanceof Literal l) {
            String text = l.token().lexeme();
            switch (l.token().type()) {
                case INT_LIT -> mv.visitLdcInsn(Integer.parseInt(text));
                case LONG_LIT -> mv.visitLdcInsn(Long.parseLong(text));
                case DOUBLE_LIT -> mv.visitLdcInsn(Double.parseDouble(text.toLowerCase().replace("d", "")));
                case FLOAT_LIT -> mv.visitLdcInsn(Float.parseFloat(text.toLowerCase().replace("f", "")));
                case STRING_LIT -> mv.visitLdcInsn(text);
                case TRUE -> mv.visitInsn(ICONST_1);
                case FALSE -> mv.visitInsn(ICONST_0);
                case NULL -> mv.visitInsn(ACONST_NULL);
                default -> throw new UnsupportedOperationException("literal " + l.token().type());
            }
        } else if (e instanceof Unary u) {
            switch (u.operator()) {
                case MINUS:
                    if (u.operand() instanceof Literal lit && lit.token().type() == TokenType.LONG_LIT) {
                        mv.visitLdcInsn(Long.parseLong("-" + lit.token().lexeme()));
                        break;
                    }
                    if (u.operand() instanceof Literal lit && lit.token().type() == TokenType.INT_LIT) {
                        mv.visitLdcInsn(Integer.parseInt("-" + lit.token().lexeme()));
                        break;
                    }
                    emitExpression(u.operand(), mv);
                    mv.visitInsn(INEG + offset(analyzed.types().get(u)));
                    break;
                case NOT:
                    emitExpression(u.operand(), mv);
                    mv.visitInsn(ICONST_1);
                    mv.visitInsn(IXOR);
                    break;
                default:
                    throw new UnsupportedOperationException("operator " + u.operator());
            }
            ;
        } else if (e instanceof Call c) {
            if (c.callee() instanceof VariableReference ref) {
                Constructor<?> ctor = analyzed.javaConstructors().get(c);
                if (ctor != null) {
                    String owner = Type.getInternalName(ctor.getDeclaringClass());
                    mv.visitTypeInsn(NEW, owner);
                    mv.visitInsn(DUP);
                    for (int i = 0; i < c.arguments().size(); i++) {
                        Expression arg = c.arguments().get(i);
                        emitValue(arg, Types.fromJava(ctor.getParameterTypes()[i]), mv);
                    }
                    mv.visitMethodInsn(INVOKESPECIAL, owner, "<init>", Type.getConstructorDescriptor(ctor), false);
                    return;
                }

                if (analyzed.types().get(c) instanceof VType.StructType struct && functionSignatures.get(ref.name()) == null) {
                    List<AnalyzedScript.FieldInfo> fields = analyzed.structs().get(struct.name());
                    String internal = structClass(struct.name());
                    StringBuilder descriptor = new StringBuilder("(");
                    mv.visitTypeInsn(NEW, internal);
                    mv.visitInsn(DUP);
                    for (int i = 0; i < fields.size(); i++) {
                        emitValue(c.arguments().get(i), fields.get(i).type(), mv);
                        descriptor.append(typeOf(fields.get(i).type()));
                    }
                    mv.visitMethodInsn(INVOKESPECIAL, internal, "<init>", descriptor.append(")V").toString(), false);
                    return;
                }
                
                if (functionSignatures.get(ref.name()) == null) {
                    Expression arg = c.arguments().get(0);
                    emitExpression(arg, mv);
                    narrow(analyzed.types().get(arg), analyzed.types().get(c), mv);
                    return;
                }

                FunctionType sig = functionSignatures.get(ref.name());

                for (int i = 0; i < c.arguments().size(); i++) {
                    Expression arg = c.arguments().get(i);
                    emitValue(arg, sig.params().get(i), mv);
                }
                mv.visitMethodInsn(INVOKESTATIC, scriptName, ref.name(), descriptorOf(sig), false);
            } else if (c.callee() instanceof MemberAccess member) {
                Method resolvedMethod = analyzed.javaMembers().get(c);
                if (resolvedMethod == null || !Modifier.isStatic(resolvedMethod.getModifiers())) {
                    emitExpression(member.target(), mv);
                }
                if (analyzed.types().get(member.target()) instanceof VType.ListType list) {
                    emitListCall(list, member.memberName(), c.arguments(), mv);
                    return;
                }
                Method m = analyzed.javaMembers().get(c);

                boolean isVarArgs = m.isVarArgs();
                int fixedParams = m.getParameterCount() - 1;

                for (int i = 0; i < c.arguments().size(); i++) {
                    Expression arg = c.arguments().get(i);

                    if (isVarArgs && i >= fixedParams) {
                        Class<?> arrayType = m.getParameterTypes()[fixedParams];
                        Class<?> componentType = arrayType.getComponentType();
                        String componentInternal = Type.getInternalName(componentType);

                        mv.visitInsn(ICONST_1);
                        mv.visitTypeInsn(ANEWARRAY, componentInternal);
                        mv.visitInsn(DUP);
                        mv.visitInsn(ICONST_0);
                        emitValue(arg, Types.fromJava(componentType), mv);
                        mv.visitInsn(AASTORE);
                    } else {
                        emitValue(arg, Types.fromJava(m.getParameterTypes()[i]), mv);
                    }
                }
                invokeJava(m, mv);
            } else {
                throw new UnsupportedOperationException("call on " + c.callee().getClass().getSimpleName());
            }
        } else if (e instanceof InterpolatedString is) {
            emitInterpolated(is, false, mv);
        } else if (e instanceof ListLiteral list) {
            emitListLiteral(list, mv);
        } else if (e instanceof MemberAccess ma && analyzed.types().get(ma.target()) instanceof VType.StructType struct) {
            emitExpression(ma.target(), mv);
            VType field = structFieldType(struct, ma.memberName());
            mv.visitFieldInsn(GETFIELD, structClass(struct.name()), ma.memberName(), typeOf(field));
         } else if (e instanceof MemberAccess ma && analyzed.types().get(ma.target()) instanceof VType.ListType) {
            emitExpression(ma.target(), mv);
            if (ma.memberName().equals("size")) {
                mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "size", "()I", true);
            } else {
                mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "isEmpty", "()Z", true);
            }
        } else if (e instanceof MemberAccess ma) {
            Field f = analyzed.javaFields().get(ma);
            if (f != null) {
                mv.visitFieldInsn(GETSTATIC, Type.getInternalName(f.getDeclaringClass()), f.getName(), Type.getDescriptor(f.getType()));
                return;
            }
            emitExpression(ma.target(), mv);
            invokeJava(analyzed.javaMembers().get(ma), mv);
        } else
            throw new UnsupportedOperationException(e.getClass().getSimpleName());
    }

    private void emitInterpolated(InterpolatedString is, boolean escapeTags, MethodVisitor mv) {
        mv.visitTypeInsn(NEW, "java/lang/StringBuilder");
        mv.visitInsn(DUP);
        mv.visitMethodInsn(INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false);

        for (Expression exp : is.parts()) {
            VType type = analyzed.types().get(exp);
            emitExpression(exp, mv);
            if (escapeTags && !(exp instanceof Literal) && !Types.isNumeric(type) && type != VType.Prim.BOOL) {
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/String", "valueOf", "(Ljava/lang/Object;)Ljava/lang/String;", false);
                mv.visitMethodInsn(INVOKESTATIC, "net/kyori/adventure/text/minimessage/MiniMessage", "miniMessage",
                        "()Lnet/kyori/adventure/text/minimessage/MiniMessage;", true);
                mv.visitInsn(SWAP);
                mv.visitMethodInsn(INVOKEINTERFACE, "net/kyori/adventure/text/minimessage/MiniMessage", "escapeTags",
                        "(Ljava/lang/String;)Ljava/lang/String;", true);
                type = VType.Prim.STRING;
            }
            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "append", appendDescriptor(type), false);
        }

        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false);
    }

    private void emitComparison(Binary b, MethodVisitor mv) {
        VType leftType = analyzed.types().get(b.left());
        VType rightType = analyzed.types().get(b.right());
        VType operandType = Types.widerNumeric(leftType, rightType);

        boolean equality = b.operator() == TokenType.EQUALS || b.operator() == TokenType.NOT_EQUALS;
        if (equality && isObjectEquality(leftType, rightType)) {
            emitEqualityOperand(b.left(), leftType, rightType, mv);
            emitEqualityOperand(b.right(), rightType, leftType, mv);
            mv.visitMethodInsn(INVOKESTATIC, "java/util/Objects", "equals", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
            if (b.operator() == TokenType.NOT_EQUALS) {
                mv.visitInsn(ICONST_1);
                mv.visitInsn(IXOR);
            }
            return;
        }

        emitExpression(b.left(), mv);
        convert(leftType, operandType, mv);
        emitExpression(b.right(), mv);
        convert(rightType, operandType, mv);

        Label trueLabel = new Label();
        Label endLabel = new Label();

        if (operandType == VType.Prim.INT || operandType == VType.Prim.BOOL) {
            int opCode = switch (b.operator()) {
                case LESS_THAN -> IF_ICMPLT;
                case GREATER_THAN -> IF_ICMPGT;
                case LESS_THAN_EQUALS -> IF_ICMPLE;
                case GREATER_THAN_EQUALS -> IF_ICMPGE;
                case EQUALS -> IF_ICMPEQ;
                case NOT_EQUALS -> IF_ICMPNE;
                default -> throw new UnsupportedOperationException("operator " + b.operator());
            };
            mv.visitJumpInsn(opCode, trueLabel);
        } else if (!Types.isNumeric(operandType)) {
            mv.visitJumpInsn(b.operator() == TokenType.EQUALS ? IF_ACMPEQ : IF_ACMPNE, trueLabel);
        } else {
            if (operandType == VType.Prim.LONG) {
                mv.visitInsn(LCMP);
            } else if (operandType == VType.Prim.FLOAT) {
                mv.visitInsn(FCMPG);
            } else {
                mv.visitInsn(DCMPG);
            }

            int jump = switch (b.operator()) {
                case LESS_THAN -> IFLT;
                case GREATER_THAN -> IFGT;
                case LESS_THAN_EQUALS -> IFLE;
                case GREATER_THAN_EQUALS -> IFGE;
                case EQUALS -> IFEQ;
                case NOT_EQUALS -> IFNE;
                default -> throw new UnsupportedOperationException("operator " + b.operator());
            };
            mv.visitJumpInsn(jump, trueLabel);
        }
        mv.visitInsn(ICONST_0);
        mv.visitJumpInsn(GOTO, endLabel);
        mv.visitLabel(trueLabel);
        mv.visitInsn(ICONST_1);
        mv.visitLabel(endLabel);
    }

    private static boolean isObjectEquality(VType left, VType right) {
        if (left == VType.Prim.NULL || right == VType.Prim.NULL) return false;
        return isReference(Types.stripNullable(left)) && isReference(Types.stripNullable(right));
    }

    private static boolean isReference(VType type) {
        return type == VType.Prim.STRING || type instanceof VType.JavaType || type instanceof VType.ListType || type instanceof VType.StructType;
    }

    private void emitEqualityOperand(Expression e, VType type, VType otherType, MethodVisitor mv) {
        emitExpression(e, mv);
        if (!Types.isEnum(Types.stripNullable(type)) || Types.stripNullable(otherType) != VType.Prim.STRING) return;

        Label isNull = new Label();
        Label done = new Label();
        mv.visitInsn(DUP);
        mv.visitJumpInsn(IFNULL, isNull);
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Enum", "name", "()Ljava/lang/String;", false);
        mv.visitJumpInsn(GOTO, done);
        mv.visitLabel(isNull);
        mv.visitInsn(POP);
        mv.visitInsn(ACONST_NULL);
        mv.visitLabel(done);
    }

    private void emitLogical(Binary b, MethodVisitor mv) {
        Label endLabel = new Label();

        if (b.operator() == TokenType.AND) {
            Label falseLabel = new Label();
            emitExpression(b.left(), mv);
            mv.visitJumpInsn(IFEQ, falseLabel);
            emitExpression(b.right(), mv);
            mv.visitJumpInsn(IFEQ, falseLabel);
            mv.visitInsn(ICONST_1);
            mv.visitJumpInsn(GOTO, endLabel);
            mv.visitLabel(falseLabel);
            mv.visitInsn(ICONST_0);
            mv.visitLabel(endLabel);
        } else {
            Label trueLabel = new Label();
            emitExpression(b.left(), mv);
            mv.visitJumpInsn(IFNE, trueLabel);
            emitExpression(b.right(), mv);
            mv.visitJumpInsn(IFNE, trueLabel);
            mv.visitInsn(ICONST_0);
            mv.visitJumpInsn(GOTO, endLabel);
            mv.visitLabel(trueLabel);
            mv.visitInsn(ICONST_1);
            mv.visitLabel(endLabel);
        }
    }

    private int offset(VType t) {
        return switch (t) {
            case VType.Prim.INT, VType.Prim.BOOL -> 0;
            case VType.Prim.LONG -> 1;
            case VType.Prim.FLOAT -> 2;
            case VType.Prim.DOUBLE -> 3;
            default -> 4;
        };
    }

    private void convert(VType from, VType to, MethodVisitor mv) {
        if (from == to)
            return;
        if (from == VType.Prim.INT && to == VType.Prim.LONG)
            mv.visitInsn(I2L);
        if (from == VType.Prim.INT && to == VType.Prim.FLOAT)
            mv.visitInsn(I2F);
        if (from == VType.Prim.INT && to == VType.Prim.DOUBLE)
            mv.visitInsn(I2D);
        if (from == VType.Prim.LONG && to == VType.Prim.FLOAT)
            mv.visitInsn(L2F);
        if (from == VType.Prim.LONG && to == VType.Prim.DOUBLE)
            mv.visitInsn(L2D);
        if (from == VType.Prim.FLOAT && to == VType.Prim.DOUBLE)
            mv.visitInsn(F2D);
        if (isComponentConversion(from, to)) {
            mv.visitMethodInsn(INVOKESTATIC, "net/kyori/adventure/text/minimessage/MiniMessage", "miniMessage",
                    "()Lnet/kyori/adventure/text/minimessage/MiniMessage;", true);
            mv.visitInsn(SWAP);
            mv.visitMethodInsn(INVOKEINTERFACE, "net/kyori/adventure/text/minimessage/MiniMessage", "deserializeOrNull",
                    "(Ljava/lang/Object;)Lnet/kyori/adventure/text/Component;", true);
        }
    }

    private static boolean isComponentConversion(VType from, VType to) {
        if (Types.stripNullable(from) != VType.Prim.STRING) return false;
        if (!(Types.stripNullable(to) instanceof VType.JavaType j)) return false;
        return j.cls() == net.kyori.adventure.text.Component.class || j.cls() == net.kyori.adventure.text.ComponentLike.class;
    }

    private void emitValue(Expression e, VType to, MethodVisitor mv) {
        VType from = analyzed.types().get(e);
        if (e instanceof InterpolatedString is && isComponentConversion(from, to)) {
            emitInterpolated(is, true, mv);
        } else {
            emitExpression(e, mv);
        }
        convert(from, to, mv);
    }

    private void emitStructClasses() {
        for (Map.Entry<String, List<AnalyzedScript.FieldInfo>> entry : analyzed.structs().entrySet()) {
            String internal = structClass(entry.getKey());
            List<AnalyzedScript.FieldInfo> fields = entry.getValue();

            ClassWriter sw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
            sw.visit(V21, ACC_PUBLIC | ACC_FINAL, internal, null, "java/lang/Object", null);

            StringBuilder ctor = new StringBuilder("(");
            for (AnalyzedScript.FieldInfo field : fields) {
                sw.visitField(ACC_PUBLIC, field.name(), typeOf(field.type()), null, null).visitEnd();
                ctor.append(typeOf(field.type()));
            }
            ctor.append(")V");

            MethodVisitor init = sw.visitMethod(ACC_PUBLIC, "<init>", ctor.toString(), null, null);
            init.visitCode();
            init.visitVarInsn(ALOAD, 0);
            init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            int slot = 1;
            for (AnalyzedScript.FieldInfo field : fields) {
                init.visitVarInsn(ALOAD, 0);
                init.visitVarInsn(ILOAD + offset(field.type()), slot);
                init.visitFieldInsn(PUTFIELD, internal, field.name(), typeOf(field.type()));
                slot += (field.type() == VType.Prim.LONG || field.type() == VType.Prim.DOUBLE) ? 2 : 1;
            }
            init.visitInsn(RETURN);
            init.visitMaxs(0, 0);
            init.visitEnd();

            String sb = "java/lang/StringBuilder";
            MethodVisitor str = sw.visitMethod(ACC_PUBLIC, "toString", "()Ljava/lang/String;", null, null);
            str.visitCode();
            str.visitTypeInsn(NEW, sb);
            str.visitInsn(DUP);
            str.visitLdcInsn(entry.getKey() + "(");
            str.visitMethodInsn(INVOKESPECIAL, sb, "<init>", "(Ljava/lang/String;)V", false);
            for (int i = 0; i < fields.size(); i++) {
                AnalyzedScript.FieldInfo field = fields.get(i);
                str.visitLdcInsn((i == 0 ? "" : ", ") + field.name() + "=");
                str.visitMethodInsn(INVOKEVIRTUAL, sb, "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
                str.visitVarInsn(ALOAD, 0);
                str.visitFieldInsn(GETFIELD, internal, field.name(), typeOf(field.type()));
                str.visitMethodInsn(INVOKEVIRTUAL, sb, "append", appendDescriptor(field.type()), false);
            }
            str.visitLdcInsn(")");
            str.visitMethodInsn(INVOKEVIRTUAL, sb, "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
            str.visitMethodInsn(INVOKEVIRTUAL, sb, "toString", "()Ljava/lang/String;", false);
            str.visitInsn(ARETURN);
            str.visitMaxs(0, 0);
            str.visitEnd();

            sw.visitEnd();
            structClasses.put(internal, sw.toByteArray());
        }
    }

    private String appendDescriptor(VType type) {
        return switch (type) {
            case VType.Prim.INT -> "(I)Ljava/lang/StringBuilder;";
            case VType.Prim.LONG -> "(J)Ljava/lang/StringBuilder;";
            case VType.Prim.FLOAT -> "(F)Ljava/lang/StringBuilder;";
            case VType.Prim.DOUBLE -> "(D)Ljava/lang/StringBuilder;";
            case VType.Prim.BOOL -> "(Z)Ljava/lang/StringBuilder;";
            case VType.Prim.STRING -> "(Ljava/lang/String;)Ljava/lang/StringBuilder;";
            default -> "(Ljava/lang/Object;)Ljava/lang/StringBuilder;";
        };
    }

    private void invokeJava(Method m, MethodVisitor mv) {
        String owner = Type.getInternalName(m.getDeclaringClass());
        String name = m.getName();
        String descriptor = Type.getMethodDescriptor(m);
        boolean isInterface = m.getDeclaringClass().isInterface();

        if (Modifier.isStatic(m.getModifiers())) {
            mv.visitMethodInsn(INVOKESTATIC, owner, name, descriptor, isInterface);
        } else if (isInterface) {
            mv.visitMethodInsn(INVOKEINTERFACE, owner, name, descriptor, isInterface);
        } else {
            mv.visitMethodInsn(INVOKEVIRTUAL, owner, name, descriptor, false);
        }

        switch (m.getReturnType().getName()) {
            case "java.lang.Integer" ->
                mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false);
            case "java.lang.Long" -> mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Long", "longValue", "()J", false);
            case "java.lang.Float" -> mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Float", "floatValue", "()F", false);
            case "java.lang.Double" ->
                mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Double", "doubleValue", "()D", false);
            case "java.lang.Boolean" ->
                mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false);
            case "java.lang.Short" -> mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Short", "shortValue", "()S", false);
            case "java.lang.Byte" -> mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Byte", "byteValue", "()B", false);
            default -> {
            }
        }
    }

    private void narrow(VType from, VType to, MethodVisitor mv) {
        if (from == to) return;
        if (from == VType.Prim.INT && to == VType.Prim.LONG) mv.visitInsn(I2L);
        if (from == VType.Prim.INT && to == VType.Prim.FLOAT) mv.visitInsn(I2F);
        if (from == VType.Prim.INT && to == VType.Prim.DOUBLE) mv.visitInsn(I2D);
        if (from == VType.Prim.LONG && to == VType.Prim.INT) mv.visitInsn(L2I);
        if (from == VType.Prim.LONG && to == VType.Prim.FLOAT) mv.visitInsn(L2F);
        if (from == VType.Prim.LONG && to == VType.Prim.DOUBLE) mv.visitInsn(L2D);
        if (from == VType.Prim.FLOAT && to == VType.Prim.INT) mv.visitInsn(F2I);
        if (from == VType.Prim.FLOAT && to == VType.Prim.LONG) mv.visitInsn(F2L);
        if (from == VType.Prim.FLOAT && to == VType.Prim.DOUBLE) mv.visitInsn(F2D);
        if (from == VType.Prim.DOUBLE && to == VType.Prim.INT) mv.visitInsn(D2I);
        if (from == VType.Prim.DOUBLE && to == VType.Prim.LONG) mv.visitInsn(D2L);
        if (from == VType.Prim.DOUBLE && to == VType.Prim.FLOAT) mv.visitInsn(D2F);
    }

    private void emitDelayMethod(ClassWriter cw, PendingDelay delay) {
        StringBuilder desc = new StringBuilder("(");
        for (Symbol c : delay.captured()) desc.append(typeOf(c.type()));
        desc.append(")V");

        MethodVisitor mv = cw.visitMethod(ACC_PRIVATE | ACC_STATIC | ACC_SYNTHETIC, delay.methodName(), desc.toString(), null, null);
        mv.visitCode();
        mv.visitMethodInsn(INVOKESTATIC, "com/borpborp/vexora/core/LoopGuard", "prepare", "()V", false);
        currentReturn = VType.Prim.VOID;
        slots.clear();
        nextSlot = 0;
        for (Symbol c : delay.captured()) {
            slots.put(c.name(), nextSlot);
            nextSlot += (c.type() == VType.Prim.LONG || c.type() == VType.Prim.DOUBLE) ? 2 : 1;
        }

        for (Statement st : delay.statement().body()) {
            emitStatement(st, mv);
        }

        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }
}
