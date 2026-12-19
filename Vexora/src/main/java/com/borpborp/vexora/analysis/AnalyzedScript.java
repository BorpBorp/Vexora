package com.borpborp.vexora.analysis;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import com.borpborp.vexora.core.AST;

public record AnalyzedScript(
    AST.Script script,
    Map<AST.Expression, VType> types,
    Map<AST.Expression, Symbol> resolved,
    Map<AST.Expression, Method> javaMembers,
    Map<AST.Expression, Field> javaFields,
    Map<AST.Expression, Constructor<?>> javaConstructors,
    Map<AST.ScriptEventHandler, Class<?>> events,
    Map<AST.ScriptEventHandler, List<Method>> eventParams,
    Map<AST.FunctionDeclaration, VType.FunctionType> functionTypes,
    Map<AST.Statement, Symbol> declarations,
    List<Diagnostic> diagnostics,
    Map<AST.DelayStatement, List<Symbol>> delayCaptures,
    Map<String, List<AnalyzedScript.FieldInfo>> structs
) {
    public record FieldInfo(String name, VType type) {}

    public boolean hasErrors() {
        return !diagnostics.isEmpty();
    }
}
