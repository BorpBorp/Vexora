package com.borpborp.vexora.analysis;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import com.borpborp.vexora.core.AST;

public record AnalyzedScript(
    AST.Script script,
    Map<AST.Expression, VType> types,
    Map<AST.Expression, Symbol> resolved,
    Map<AST.Expression, Method> javaMembers,
    Map<AST.ScriptEventHandler, Class<?>> events,
    Map<AST.ScriptEventHandler, Method> eventParams,
    List<Diagnostic> diagnostics
) {
    public boolean hasErrors() {
        return !diagnostics.isEmpty();
    }
}
