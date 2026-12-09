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

import static org.objectweb.asm.Opcodes.*;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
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
        if (t instanceof VType.Nullable n)
            return typeOf(n.inner()); // nullable primitives: sort out later
        throw new IllegalStateException("Can't make a descriptor for " + t);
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
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL, scriptName, null, "java/lang/Object", null);
        cw.visitField(ACC_PUBLIC | ACC_STATIC, "$plugin", "Lorg/bukkit/plugin/Plugin;", null, null).visitEnd();
        cw.visitField(ACC_PUBLIC | ACC_STATIC, "$owner", "Ljava/lang/String;", null, null).visitEnd();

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

            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }

        MethodVisitor init = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "$init", "()V", null, null);
        init.visitCode();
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
            emitExpression(r.value(), mv);
            convert(analyzed.types().get(r.value()), currentReturn, mv);
            mv.visitInsn(IRETURN + offset(currentReturn));
        } else if (s instanceof LocalDeclaration d) {
            Symbol sym = analyzed.declarations().get(d);
            VType declaredType = analyzed.declarations().get(d).type();

            if (fieldSymbols.contains(sym)) {
                if (d.initializer() != null) {
                    emitExpression(d.initializer(), mv);
                    convert(analyzed.types().get(d.initializer()), declaredType, mv);
                    mv.visitFieldInsn(PUTSTATIC, scriptName, d.name(), typeOf(declaredType));
                }
            } else {
                slots.put(d.name(), nextSlot);
                int slot = nextSlot;
                nextSlot += (declaredType == VType.Prim.LONG || declaredType == VType.Prim.DOUBLE) ? 2 : 1;

                if (d.initializer() != null) {
                    emitExpression(d.initializer(), mv);
                    convert(analyzed.types().get(d.initializer()), declaredType, mv);
                    mv.visitVarInsn(ISTORE + offset(declaredType), slot);
                }
            }
        } else if (s instanceof AssignStatement a) {
            if (a.target() instanceof VariableReference target) {
                Symbol sym = analyzed.resolved().get(target);
                VType varType = analyzed.types().get(target);

                if (fieldSymbols.contains(sym)) {
                    emitExpression(a.value(), mv);
                    convert(analyzed.types().get(a.value()), varType, mv);
                    mv.visitFieldInsn(PUTSTATIC, scriptName, target.name(), typeOf(sym.type()));
                    return;
                }

                emitExpression(a.value(), mv);
                convert(analyzed.types().get(a.value()), varType, mv);
                mv.visitVarInsn(ISTORE + offset(varType), slots.get(target.name()));
            } else if (a.target() instanceof MemberAccess member) {
                Method setter = analyzed.javaMembers().get(member);

                emitExpression(member.target(), mv);
                emitExpression(a.value(), mv);
                convert(analyzed.types().get(a.value()), Types.fromJava(setter.getParameterTypes()[0]), mv);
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

            for (Statement st : i.thenBody()) {
                emitStatement(st, mv);
            }
            mv.visitJumpInsn(GOTO, endLabel);

            mv.visitLabel(elseLabel);
            for (Statement st : i.elseBody()) {
                emitStatement(st, mv);
            }
            mv.visitLabel(endLabel);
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

            emitExpression(d.duration(), mv);
            convert(analyzed.types().get(d.duration()), VType.Prim.LONG, mv);
            mv.visitLdcInsn(50L);
            mv.visitInsn(LDIV);

            mv.visitMethodInsn(INVOKEINTERFACE, "org/bukkit/scheduler/BukkitScheduler", "runTaskLater",
                    "(Lorg/bukkit/plugin/Plugin;Ljava/lang/Runnable;J)Lorg/bukkit/scheduler/BukkitTask;", true);
            mv.visitFieldInsn(GETSTATIC, scriptName, "$owner", "Ljava/lang/String;");
            mv.visitMethodInsn(INVOKESTATIC, "com/borpborp/vexora/core/ScriptTasks", "track","(Lorg/bukkit/scheduler/BukkitTask;Ljava/lang/String;)V", false);
        } else throw new UnsupportedOperationException(s.getClass().getSimpleName());
    }

    private void emitExpression(Expression e, MethodVisitor mv) {
        if (e instanceof VariableReference v) {
            Symbol analyzerSymbol = analyzed.resolved().get(v);

            if (analyzerSymbol != null && analyzerSymbol.kind() == Symbol.Kind.GLOBAL) {
                mv.visitMethodInsn(INVOKESTATIC, "org/bukkit/Bukkit", "getServer", "()Lorg/bukkit/Server;", false);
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

            emitExpression(b.left(), mv);
            convert(analyzed.types().get(b.left()), analyzed.types().get(b), mv);
            emitExpression(b.right(), mv);
            convert(analyzed.types().get(b.right()), analyzed.types().get(b), mv);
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
                        emitExpression(arg, mv);
                        convert(analyzed.types().get(arg), Types.fromJava(ctor.getParameterTypes()[i]), mv);
                    }
                    mv.visitMethodInsn(INVOKESPECIAL, owner, "<init>", Type.getConstructorDescriptor(ctor), false);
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
                    emitExpression(arg, mv);
                    convert(analyzed.types().get(arg), sig.params().get(i), mv);
                }
                mv.visitMethodInsn(INVOKESTATIC, scriptName, ref.name(), descriptorOf(sig), false);
            } else if (c.callee() instanceof MemberAccess member) {
                emitExpression(member.target(), mv);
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
                        emitExpression(arg, mv);
                        convert(analyzed.types().get(arg), Types.fromJava(componentType), mv);
                        mv.visitInsn(AASTORE);
                    } else {
                        emitExpression(arg, mv);
                        convert(analyzed.types().get(arg), Types.fromJava(m.getParameterTypes()[i]), mv);
                    }
                }
                invokeJava(m, mv);
            } else {
                throw new UnsupportedOperationException("call on " + c.callee().getClass().getSimpleName());
            }
        } else if (e instanceof InterpolatedString is) {
            mv.visitTypeInsn(NEW, "java/lang/StringBuilder");
            mv.visitInsn(DUP);
            mv.visitMethodInsn(INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false);

            for (Expression exp : is.parts()) {
                emitExpression(exp, mv);
                mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                        appendDescriptor(analyzed.types().get(exp)), false);
            }

            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false);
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

    private void emitComparison(Binary b, MethodVisitor mv) {
        VType leftType = analyzed.types().get(b.left());
        VType rightType = analyzed.types().get(b.right());
        VType operandType = Types.widerNumeric(leftType, rightType);

        if (leftType == VType.Prim.STRING || rightType == VType.Prim.STRING)
            throw new UnsupportedOperationException("string comparison");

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
        if (from == VType.Prim.STRING && to instanceof VType.JavaType j
                && j.cls() == net.kyori.adventure.text.Component.class) {
            mv.visitMethodInsn(INVOKESTATIC, "net/kyori/adventure/text/Component", "text",
                    "(Ljava/lang/String;)Lnet/kyori/adventure/text/TextComponent;", true);
            return;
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

        if (isInterface) {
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