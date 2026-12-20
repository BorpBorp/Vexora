package com.borpborp.vexora.analysis;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentLike;

public final class JavaInterop {
    public record Resolution(Method method, String error) {
        static Resolution found(Method method) {
            return new Resolution(method, null);
        }

        static Resolution failed(String error) {
            return new Resolution(null, error);
        }
    }

    private static final Set<String> BLOCKED_OBJECT_METHODS = Set.of("wait", "notify", "notifyAll", "getClass");

    private final Map<Class<?>, List<Method>> methodCache = new ConcurrentHashMap<>();
    private final Map<Class<?>, List<Method>> staticCache = new ConcurrentHashMap<>();

    public Resolution findGetter(Class<?> owner, String property) {
        String cap = capitalize(property);
        for (String name : List.of("get" + cap, "is" + cap, property)) {
            for (Method method : methods(owner)) {
                if (!method.getName().equals(name) || method.getParameterCount() != 0) continue;
                if (method.getReturnType() == void.class) continue;
                if (name.startsWith("is") && !name.equals(property) && method.getReturnType() != boolean.class && method.getReturnType() != Boolean.class) continue;
                return Resolution.found(method);
            }
        }
        return Resolution.failed(owner.getSimpleName() + " has no property '" + property + "'");
    }

    public List<Method> findGettersOfType(Class<?> owner, String typeName) {
        List<Method> matches = new ArrayList<>();
        for (Method method : methods(owner)) {
            if (method.getParameterCount() != 0 || method.getReturnType() == void.class) continue;
            String name = method.getName();
            boolean getterName = (name.startsWith("get") && name.length() > 3) || (name.startsWith("is") && name.length() > 2);
            if (getterName && isOfType(method.getReturnType(), typeName)) matches.add(method);
        }
        if (matches.size() > 1) {
            List<Method> current = matches.stream().filter(m -> !m.isAnnotationPresent(Deprecated.class)).toList();
            if (!current.isEmpty()) return current;
        }
        return matches;
    }

    public static boolean isOfType(Class<?> cls, String typeName) {
        if (Types.describe(Types.fromJava(cls)).equals(typeName)) return true;
        for (Class<?> current = cls; current != null; current = current.getSuperclass()) {
            if (current.getSimpleName().equals(typeName)) return true;
            for (Class<?> iface : current.getInterfaces()) {
                if (isOfType(iface, typeName)) return true;
            }
        }
        return false;
    }

    public Resolution findSetter(Class<?> owner, String property, VType valueType) {
        Resolution resolution = pick(owner, "set" + capitalize(property), List.of(valueType));
        if (resolution.method() != null) return resolution;
        return Resolution.failed(owner.getSimpleName() + " has no settable property '" + property + "' that accepts " + Types.describe(valueType));
    }


    public record ConstructorResolution(Constructor<?> constructor, String error) {}

    public ConstructorResolution findConstructor(Class<?> owner, List<VType> argTypes) {
        int bestCost = Integer.MAX_VALUE;
        List<Constructor<?>> best = new ArrayList<>();

        for (Constructor<?> c : owner.getConstructors()) {
            if (c.getParameterCount() != argTypes.size()) continue;
            int cost = callCost(c.getParameterTypes(), argTypes, false); // TODO: varargs constructors
            if (cost < 0) continue;
            if (cost < bestCost) {
                bestCost = cost;
                best.clear();
            }
            if (cost == bestCost) best.add(c);
        }

        if (best.isEmpty()) {
            String args = argTypes.stream().map(Types::describe).collect(Collectors.joining(", "));
            return new ConstructorResolution(null, owner.getSimpleName() + " has no constructor that takes (" + args + ")");
        }
        if (best.size() > 1) {
            List<Constructor<?>> current = best.stream().filter(c -> !c.isAnnotationPresent(Deprecated.class)).toList();
            if (current.size() == 1) return new ConstructorResolution(current.getFirst(), null);
            return new ConstructorResolution(null, "Call to '" + owner.getSimpleName() + "' is ambiguous between " + best.size() + " constructors");
        }

        return new ConstructorResolution(best.getFirst(), null);
    }

    public Resolution findMethod(Class<?> owner, String name, List<VType> argTypes) {
        Resolution resolution = pick(owner, name, argTypes);
        if (resolution.method() != null || resolution.error() != null) return resolution;
        String args = argTypes.stream().map(Types::describe).collect(Collectors.joining(", "));
        return Resolution.failed(owner.getSimpleName() + " has no method '" + name + "' that takes (" + args + ")");
    }

    public Resolution findStaticMethod(Class<?> owner, String name, List<VType> argTypes) {
        return pick(owner, name, argTypes, staticMethods(owner));
    }

    private Resolution pick(Class<?> owner, String name, List<VType> argTypes) {
        return pick(owner, name, argTypes, methods(owner));
    }

    private Resolution pick(Class<?> owner, String name, List<VType> argTypes, List<Method> candidates) {
        int bestCost = Integer.MAX_VALUE;
        List<Method> best = new ArrayList<>();

        for (Method method : candidates) {
            if (!method.getName().equals(name)) continue;
            Class<?>[] params = method.getParameterTypes();

            boolean varArgs = method.isVarArgs();
            int fixed = varArgs ? params.length - 1 : params.length;

            if (varArgs) {
                if (argTypes.size() < fixed) continue;
            } else {
                if (params.length != argTypes.size()) continue;
            }

            int cost = callCost(method.getParameterTypes(), argTypes, varArgs);
            if (cost < 0) continue;
            if (cost < bestCost) {
                bestCost = cost;
                best.clear();
            }
            if (cost == bestCost) best.add(method);
        }

        if (best.size() > 1) {
            List<Method> nonVarArgs = best.stream().filter(m -> !m.isVarArgs()).toList();
            if (nonVarArgs.size() == 1) return Resolution.found(nonVarArgs.getFirst());

            List<Method> current = nonVarArgs.stream().filter(m -> !m.isAnnotationPresent(Deprecated.class)).toList();
            if (current.size() == 1) return Resolution.found(current.getFirst());
            return Resolution.failed("Call to '" + name + "' on " + owner.getSimpleName() + " is ambiguous between " + best.size() + " overloads");
        }
        return best.isEmpty() ? new Resolution(null, null) : Resolution.found(best.getFirst());
    }

    private static int callCost(Class<?>[] params, List<VType> args, boolean varArgs) {
        int total = 0;
        int fixed = varArgs ? params.length - 1 : params.length;


        for (int i = 0; i < fixed; i++) {
            int cost = conversionCost(params[i], args.get(i));
            if (cost < 0) return -1;
            total += cost;
        }
        if (varArgs) {
            Class<?> component = params[fixed].getComponentType();
            for (int i = fixed; i < args.size(); i++) {
                int cost = conversionCost(component, args.get(i));
                if (cost < 0) return - 1;
                total += cost;
            }
        }
        return total;
    }

    static int conversionCost(Class<?> param, VType arg) {
        if (Types.isError(arg)) return 0;
        if (arg == VType.Prim.NULL) return param.isPrimitive() ? -1 : 1;

        VType type = Types.stripNullable(arg);
        if (type instanceof VType.JavaType java) {
            if (param == java.cls()) return 0;
            return param.isAssignableFrom(java.cls()) ? 1 : -1;
        }
        if (!(type instanceof VType.Prim prim)) return -1;

        return switch (prim) {
            case INT -> numericCost(param, 0);
            case LONG -> numericCost(param, 1);
            case FLOAT -> numericCost(param, 2);
            case DOUBLE -> numericCost(param, 3);
            case BOOL -> param == boolean.class ? 0 : param == Boolean.class ? 1 : param == Object.class ? 3 : -1;
            case STRING -> {
                if (param == String.class) yield 0;
                if (param == Component.class || param == ComponentLike.class) yield 2;
                if (param == CharSequence.class) yield 2;
                yield param == Object.class ? 3 : -1;
            }
            case VOID, NULL -> -1;
        };
    }

    private static int numericCost(Class<?> param, int rank) {
        int paramRank = switch (param.getName()) {
            case "int", "java.lang.Integer" -> 0;
            case "long", "java.lang.Long" -> 1;
            case "float", "java.lang.Float" -> 2;
            case "double", "java.lang.Double" -> 3;
            default -> -1;
        };
        if (paramRank < 0) return param == Number.class || param == Object.class ? 3 : -1;
        if (paramRank < rank) return -1;
        int cost = paramRank - rank;
        return param.isPrimitive() ? cost : cost + 1;
    }

    private List<Method> methods(Class<?> owner) {
        return methodCache.computeIfAbsent(owner, JavaInterop::collectMethods);
    }

    private List<Method> staticMethods(Class<?> owner) {
        return staticCache.computeIfAbsent(owner, cls -> {
            try {
                return java.util.Arrays.stream(cls.getMethods())
                    .filter(m -> Modifier.isStatic(m.getModifiers()) && !m.isSynthetic())
                    .toList();
            } catch (LinkageError e) {
                return List.of();
            }
        });
    }

    private static List<Method> collectMethods(Class<?> owner) {
        Method[] all;
        try {
            all = owner.getMethods();
        } catch (LinkageError e) {
            return List.of();
        }

        Map<String, Method> bySignature = new LinkedHashMap<>();
        for (Method method : all) {
            if (Modifier.isStatic(method.getModifiers()) || method.isBridge() || method.isSynthetic()) continue;
            if (method.getDeclaringClass() == Object.class && BLOCKED_OBJECT_METHODS.contains(method.getName())) continue;
            String key = method.getName() + Arrays.toString(method.getParameterTypes());
            Method existing = bySignature.get(key);
            if (existing == null || existing.getReturnType().isAssignableFrom(method.getReturnType())) {
                bySignature.put(key, method);
            }
        }
        return List.copyOf(bySignature.values());
    }

    private static String capitalize(String name) {
        return name.isEmpty() ? name : Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }
}
