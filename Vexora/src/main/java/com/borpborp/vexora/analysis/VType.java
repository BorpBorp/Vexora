package com.borpborp.vexora.analysis;

import java.util.List;

public sealed interface VType {
    enum Prim implements VType { INT, LONG, FLOAT, DOUBLE, STRING, BOOL, VOID, NULL }

    record JavaType(Class<?> cls) implements VType {}

    record Nullable(VType inner) implements VType {}

    record FunctionType(List<VType> params, VType returnType) implements VType {}

    record ListType(VType element) implements VType {}

    record StructType(String name) implements VType {}

    enum Error implements VType { INSTANCE }
}
