package com.borpborp.vexora.core;

import java.util.List;

public final class AST {
    public record Script(String name, List<Statement> topLevel, List<FunctionDeclaration> functions, List<StructDeclaration> structs, List<ScriptEventHandler> handlers, List<UseDeclaration> uses) {}

    public record ScriptEventHandler(String eventName, List<HandlerParameter> parameters, List<Statement> body, int line) {}

    public sealed interface Statement permits LocalDeclaration, IfStatement, ExpressionStatement, FunctionDeclaration, ReturnStatement, AssignStatement, DelayStatement,
        WhileStatement, ForStatement, ForEachStatement, BreakStatement, ContinueStatement {
        int line();
    }

    public sealed interface Assignable permits VariableReference, MemberAccess {
        int line();
    }

    public record TypeRef(String name, boolean nullable, TypeRef element) {
        public TypeRef(String name, boolean nullable) {
            this(name, nullable, null);
        }
    }

    public record FunctionParameter(TypeRef typeName, String name) {}
    
    public record HandlerParameter(TypeRef typeName, String name) {}

    public record LocalDeclaration(TypeRef typeName, String name, Expression initializer, int line) implements Statement {}

    public record StructField(TypeRef typeName, String name) {}

    public record StructDeclaration(String name, List<StructField> fields, int line) {}

    public record UseDeclaration(String name, String alias, int line) {}

    public record FunctionDeclaration(String name, List<FunctionParameter> parameters, TypeRef returnType, List<Statement> functionBody, int line) implements Statement {}

    public record IfStatement(Expression condition, List<Statement> thenBody, List<Statement> elseBody, int line) implements Statement {}

    public record ExpressionStatement(Expression expression, int line) implements Statement {}

    public record AssignStatement(Assignable target, Expression value, int line) implements Statement {}

    public record ReturnStatement(Expression value, int line) implements Statement {}

    public record DelayStatement(Expression duration, List<Statement> body, int line) implements Statement {}

    public record WhileStatement(Expression condition, List<Statement> body, int line) implements Statement {}

    public record ForStatement(String variable, Expression start, Expression end, Expression step, List<Statement> body, int line) implements Statement {}

    public record ForEachStatement(String variable, Expression iterable, List<Statement> body, int line) implements Statement {}

    public record BreakStatement(int line) implements Statement {}

    public record ContinueStatement(int line) implements Statement {}

    public sealed interface Expression permits Literal, VariableReference, Unary, Binary, MemberAccess, Call, InterpolatedString, ListLiteral {
        int line();
    }

    public record Literal(Lexer.Token token, int line) implements Expression {}

    public record VariableReference(String name, int line) implements Expression, Assignable {}

    public record Binary(Expression left, Lexer.TokenType operator, Expression right, int line) implements Expression {}

    public record Unary(Lexer.TokenType operator, Expression operand, int line) implements Expression {}

    public record MemberAccess(Expression target, String memberName, int line) implements Expression, Assignable {}

    public record Call(Expression callee, List<Expression> arguments, int line) implements Expression {}

    public record InterpolatedString(List<Expression> parts, int line) implements Expression {}

    public record ListLiteral(List<Expression> elements, int line) implements Expression {}
}