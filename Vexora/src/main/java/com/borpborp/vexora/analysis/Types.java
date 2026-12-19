package com.borpborp.vexora.analysis;

import java.util.Map;
import java.util.stream.Collectors;

public final class Types {
    private static final Map<Class<?>, VType.Prim> JAVA_TO_PRIM = Map.ofEntries(
        Map.entry(int.class, VType.Prim.INT),
        Map.entry(Integer.class, VType.Prim.INT),
        Map.entry(short.class, VType.Prim.INT),
        Map.entry(Short.class, VType.Prim.INT),
        Map.entry(byte.class, VType.Prim.INT),
        Map.entry(Byte.class, VType.Prim.INT),
        Map.entry(long.class, VType.Prim.LONG),
        Map.entry(Long.class, VType.Prim.LONG),
        Map.entry(float.class, VType.Prim.FLOAT),
        Map.entry(Float.class, VType.Prim.FLOAT),
        Map.entry(double.class, VType.Prim.DOUBLE),
        Map.entry(Double.class, VType.Prim.DOUBLE),
        Map.entry(boolean.class, VType.Prim.BOOL),
        Map.entry(Boolean.class, VType.Prim.BOOL),
        Map.entry(String.class, VType.Prim.STRING),
        Map.entry(void.class, VType.Prim.VOID)
    );

    private Types() {}

    public static VType fromJava(Class<?> cls) {
        VType.Prim prim = JAVA_TO_PRIM.get(cls);
        return prim != null ? prim : new VType.JavaType(cls);
    }

    public static boolean isError(VType type) {
        return type == VType.Error.INSTANCE;
    }

    public static boolean isNumeric(VType type) {
        return numericRank(type) >= 0;
    }

    public static int numericRank(VType type) {
        if (!(type instanceof VType.Prim prim)) return -1;
        return switch (prim) {
            case INT -> 0;
            case LONG -> 1;
            case FLOAT -> 2;
            case DOUBLE -> 3;
            default -> -1;
        };
    }

    public static VType widerNumeric(VType a, VType b) {
        return numericRank(a) >= numericRank(b) ? a : b;
    }

    public static boolean isNullable(VType type) {
        return type instanceof VType.Nullable || type == VType.Prim.NULL;
    }

    public static VType stripNullable(VType type) {
        return type instanceof VType.Nullable nullable ? nullable.inner() : type;
    }

    public static VType makeNullable(VType type) {
        if (type instanceof VType.Nullable || isError(type)) return type;
        return new VType.Nullable(type);
    }

    public static boolean isEnum(VType type) {
        return type instanceof VType.JavaType java && java.cls().isEnum();
    }

    public static boolean isInstance(VType type) {
        return type instanceof VType.JavaType java && java.cls().isInstance(java);
    }

    public static boolean isAssignable(VType target, VType source) {
        if (isError(target) || isError(source)) return true;
        if (target.equals(source)) return true;

        if (target instanceof VType.Nullable nullableTarget) {
            if (source == VType.Prim.NULL) return true;
            return isAssignable(nullableTarget.inner(), stripNullable(source));
        }
        if (isNullable(source)) return false;

        if (isNumeric(target) && isNumeric(source)) {
            return numericRank(source) <= numericRank(target);
        }

        if (target instanceof VType.JavaType javaTarget && source instanceof VType.JavaType javaSource) {
            return javaTarget.cls().isAssignableFrom(javaSource.cls());
        }

        if (target instanceof VType.ListType listTarget && source instanceof VType.ListType listSource) {
            return listSource.element() == null || isError(listSource.element()) || isError(listTarget.element())
                || listSource.element().equals(listTarget.element());
        }

        return source == VType.Prim.STRING && isComponent(target);
    }

    public static boolean isComponent(VType type) {
        return type instanceof VType.JavaType java
            && (java.cls() == net.kyori.adventure.text.Component.class || java.cls() == net.kyori.adventure.text.ComponentLike.class);
    }

    public static boolean isComparable(VType a, VType b) {
        if (isError(a) || isError(b)) return true;
        if (a == VType.Prim.NULL) return isNullable(b) || b instanceof VType.JavaType;
        if (b == VType.Prim.NULL) return isNullable(a) || a instanceof VType.JavaType;

        VType left = stripNullable(a);
        VType right = stripNullable(b);
        if (left.equals(right)) return true;
        if (isNumeric(left) && isNumeric(right)) return true;
        if (isEnum(left) && right == VType.Prim.STRING) return true;
        if (isEnum(right) && left == VType.Prim.STRING) return true;
        if (left instanceof VType.ListType && right instanceof VType.ListType) return isAssignable(left, right) || isAssignable(right, left);
        return left instanceof VType.JavaType l && right instanceof VType.JavaType r
            && (l.cls().isAssignableFrom(r.cls()) || r.cls().isAssignableFrom(l.cls()));
    }

    public static String describe(VType type) {
        return switch (type) {
            case VType.Prim prim -> prim.name().toLowerCase();
            case VType.Nullable nullable -> describe(nullable.inner()) + "?";
            case VType.JavaType java -> java.cls().getSimpleName();
            case VType.FunctionType function -> "function(" + function.params().stream().map(Types::describe).collect(Collectors.joining(", ")) + ")";
            case VType.ListType list -> list.element() == null ? "empty list" : "list<" + describe(list.element()) + ">";
            case VType.StructType struct -> struct.name();
            case VType.Error.INSTANCE -> "<error>";
            default -> throw new IllegalStateException("Unhandled VType: " + type);
        };
    }
}
