package com.borpborp.vexora.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import com.borpborp.vexora.core.AST.*;
import com.borpborp.vexora.core.Lexer.Token;
import com.borpborp.vexora.core.Lexer.TokenType;

public class Parser {
    public static final class ParseException extends RuntimeException {
        public ParseException(String message) {
            super(message);
        }
    }

    private static final Set<TokenType> TYPE_TOKENS = Set.of(TokenType.INT, TokenType.LONG, TokenType.DOUBLE, TokenType.FLOAT, TokenType.STRING, TokenType.BOOLEAN);

    private final String scriptName;
    private final List<Token> tokens;
    private int current = 0;

    public Parser(String scriptName, List<Token> tokens) {
        this.scriptName = scriptName;
        this.tokens = tokens;
    }

    public Script parseScript() {
        List<FunctionDeclaration> functions = new ArrayList<>();
        List<ScriptEventHandler> handlers = new ArrayList<>();
        List<StructDeclaration> structs = new ArrayList<>();
        List<Statement> topLevel = new ArrayList<>();
        List<UseDeclaration> uses = new ArrayList<>();

        skipEols();
        while (!check(TokenType.EOF)) {
            if (check(TokenType.ON)) {
                handlers.add(parseEventHandler());
            } else if (check(TokenType.USE)) {
                uses.add(parseUse());
                endStatement();
            } else if (check(TokenType.FUNCTION)) {
                functions.add(parseFunction());
            } else if (check(TokenType.STRUCT)) {
                structs.add(parseStruct());
            } else if (check(TokenType.END) || check(TokenType.ELSE) || check(TokenType.RBRACE)) {
                throw error(peek(), "Unexpected '" + peek().lexeme() + "' with no matching block");
            } else {
                topLevel.add(parseStatement());
                endStatement();
            }
            skipEols();
        }

        return new Script(scriptName, topLevel, functions, structs, handlers, uses);
    }

    private ScriptEventHandler parseEventHandler() {
        Token on = advance();
        Token event = expect(TokenType.IDENT, "Expected event name after 'on'");

        List<HandlerParameter> params = new ArrayList<>();
        if (match(TokenType.LPAREN)) {
            if (!check(TokenType.RPAREN)) {
                do {
                    Token paramName = expect(TokenType.IDENT, "Expected parameter name");
                    TypeRef type = null;
                    if (match(TokenType.COLON)) {
                        Token typeName = expect(TokenType.IDENT, "Expected a type after ':'");
                        type = new TypeRef(typeName.lexeme(), false);
                    }
                    params.add(new HandlerParameter(type, paramName.lexeme()));
                } while (match(TokenType.COMMA));
            }
            expect(TokenType.RPAREN, "Expected ')' after event parameters");
        }

        List<Statement> body = parseBody("event");
        return new ScriptEventHandler(event.lexeme(), params, body, on.line());
    }

    private StructDeclaration parseStruct() {
        Token structToken = advance();
        Token name = expect(TokenType.IDENT, "Expected struct name after 'struct'");
        skipEols();

        boolean braces = match(TokenType.LBRACE);
        TokenType close = braces ? TokenType.RBRACE : TokenType.END;
        List<StructField> fields = new ArrayList<>();

        skipEols();
        while (!check(close) && !check(TokenType.EOF)) {
            Token fieldName = expect(TokenType.IDENT, "Expected field name");
            expect(TokenType.COLON, "Expected ':' after field name");
            TypeRef type = parseType();
            fields.add(new StructField(type, fieldName.lexeme()));

            if (!match(TokenType.COMMA) && !match(TokenType.EOL) && !check(close)) {
                throw error(peek(), "Expected a new line or ',' after field");
            }
            skipEols();
        }

        expect(close, braces ? "Expected '}' to close struct" : "Expected 'end' to close struct");
        return new StructDeclaration(name.lexeme(), fields, structToken.line());
    }

    private UseDeclaration parseUse() {
        Token use = advance();
        Token name = expect(TokenType.IDENT, "Expected a class name after 'use'");
        Token alias = name;
        if (match(TokenType.AS)) alias = expect(TokenType.IDENT, "Expected an alias after 'as'");
        return new UseDeclaration(name.lexeme(), alias.lexeme(), use.line());
    }
        
    private FunctionDeclaration parseFunction() {
        Token fn = advance();
        Token name = expect(TokenType.IDENT, "Expected function name");
        expect(TokenType.LPAREN, "Expected '(' after function name");

        List<FunctionParameter> params = new ArrayList<>();
        if (!check(TokenType.RPAREN)) {
            do {
                Token paramName = expect(TokenType.IDENT, "Expected parameter name");
                TypeRef type = null;
                if (match(TokenType.COLON)) type = parseType();
                params.add(new FunctionParameter(type, paramName.lexeme()));
            } while (match(TokenType.COMMA));
        }
        expect(TokenType.RPAREN, "Expected ')' after parameters");

        TypeRef returnType = null;
        if (match(TokenType.COLON)) {
            returnType = parseType();
        }

        List<Statement> body = parseBody("function");
        return new FunctionDeclaration(name.lexeme(), params, returnType, body, fn.line());
    }

    private List<Statement> parseBlock() {
        List<Statement> body = new ArrayList<>();
        skipEols();

        while (!check(TokenType.END) && !check(TokenType.ELSE) && !check(TokenType.RBRACE) && !check(TokenType.EOF)) {
            body.add(parseStatement());
            endStatement();
            skipEols();
        }

        return body;
    }

    private Statement parseStatement() {
        if (check(TokenType.LOCAL)) return parseLocal();
        if (check(TokenType.IF)) return parseIf();
        if (check(TokenType.RETURN)) return parseReturn();
        if (check(TokenType.FUNCTION)) return parseFunction();
        if (check(TokenType.DELAY)) return parseDelay();
        if (check(TokenType.WHILE)) return parseWhile();
        if (check(TokenType.FOR)) return parseFor();
        if (check(TokenType.BREAK)) return new BreakStatement(advance().line());
        if (check(TokenType.CONTINUE)) return new ContinueStatement(advance().line());
        if (check(TokenType.STRUCT)) throw error(peek(), "Structs can only be declared at the top level");
        if (check(TokenType.USE)) throw error(peek(), "'use' can only appear at the top level");

        int line = peek().line();
        Expression expr = parseExpression();
        if (match(TokenType.ASSIGN)) {
            if (!(expr instanceof Assignable target)) {
                throw error(previous(), "Invalid assignment target");
            }
            Expression value = parseExpression();
            return new AssignStatement(target, value, line);
        }

        return new ExpressionStatement(expr, line);
    }

    private Statement parseDelay() {
        Token delay = advance();
        int line = delay.line();
        expect(TokenType.LPAREN, "Expected '(' to open delay");
        Expression exp = parseExpression();
        expect(TokenType.RPAREN, "Expected ')' to close delay");
        List<Statement> body = parseBody("delay");

        return new DelayStatement(exp, body, line);
    }

    private Statement parseWhile() {
        Token whileTok = advance();
        Expression condition = parseExpression();
        return new WhileStatement(condition, parseLoopBody("while"), whileTok.line());
    }

    private Statement parseFor() {
        Token forTok = advance();
        Token variable = expect(TokenType.IDENT, "Expected a variable name after 'for'");
        if (match(TokenType.IN)) {
            Expression iterable = parseExpression();
            return new ForEachStatement(variable.lexeme(), iterable, parseLoopBody("for"), forTok.line());
        }
        expect(TokenType.ASSIGN, "Expected '=' or 'in' after the loop variable");
        Expression start = parseExpression();
        expect(TokenType.COMMA, "Expected ',' between the start and end of the loop");
        Expression end = parseExpression();
        Expression step = null;
        if (match(TokenType.COMMA)) step = parseExpression();
        return new ForStatement(variable.lexeme(), start, end, step, parseLoopBody("for"), forTok.line());
    }

    private List<Statement> parseLoopBody(String kind) {
        skipEols();
        if (match(TokenType.LBRACE)) {
            List<Statement> body = parseBlock();
            expect(TokenType.RBRACE, "Expected '}' to close '" + kind + "'");
            return body;
        }
        expect(TokenType.DO, "Expected 'do' or '{' after the '" + kind + "' header");
        List<Statement> body = parseBlock();
        expect(TokenType.END, "Expected 'end' to close '" + kind + "'");
        return body;
    }

    private Statement parseLocal() {
        Token local = advance();
        Token name = expect(TokenType.IDENT, "Expected variable name");

        TypeRef type = null;
        if (match(TokenType.COLON)) {
            type = parseType();
        }

        Expression init = null;
        if (match(TokenType.ASSIGN)) init = parseExpression();
        return new LocalDeclaration(type, name.lexeme(), init, local.line());
    }

    private Statement parseIf() {
        Token ifTok = advance();
        Expression condition = parseExpression();
        skipEols();

        if (match(TokenType.LBRACE)) {
            List<Statement> thenBody = parseBlock();
            expect(TokenType.RBRACE, "Expected '}' to close 'if'");

            List<Statement> elseBody = new ArrayList<>();
            int save = current;
            skipEols();
            if (match(TokenType.ELSE)) {
                skipEols();
                if (check(TokenType.IF)) {
                    elseBody.add(parseIf());
                } else {
                    expect(TokenType.LBRACE, "Expected '{' after 'else'");
                    elseBody = parseBlock();
                    expect(TokenType.RBRACE, "Expected '}' to close 'else'");
                }
            } else {
                current = save;
            }
            return new IfStatement(condition, thenBody, elseBody, ifTok.line());
        }

        expect(TokenType.THEN, "Expected 'then' or '{' after condition");
        List<Statement> thenBody = parseBlock();
        List<Statement> elseBody = new ArrayList<>();
        if (match(TokenType.ELSE)) elseBody = parseBlock();
        expect(TokenType.END, "Expected 'end' to close 'if'");
        return new IfStatement(condition, thenBody, elseBody, ifTok.line());
    }

    private Statement parseReturn() {
        Token ret = advance();
        Expression value = null;
        if (!check(TokenType.EOL) && !check(TokenType.END) && !check(TokenType.ELSE) && !check(TokenType.RBRACE) && !check(TokenType.EOF)) {
            value = parseExpression();
        }
        return new ReturnStatement(value, ret.line());
    }

    private void endStatement() {
        if (match(TokenType.EOL)) return;
        if (check(TokenType.END) || check(TokenType.ELSE) || check(TokenType.RBRACE) || check(TokenType.EOF)) return;
        throw error(peek(), "Expected end of line");
    }

    private Expression parseExpression() {
        return parseOr();
    }

    private Expression parseOr() {
        Expression left = parseAnd();
        while (check(TokenType.OR)) {
            Token op = advance();
            skipEols();
            left = new Binary(left, op.type(), parseAnd(), op.line());
        }
        return left;
    }

    private Expression parseAnd() {
        Expression left = parseEquality();
        while (check(TokenType.AND)) {
            Token op = advance();
            skipEols();
            left = new Binary(left, op.type(), parseEquality(), op.line());
        }
        return left;
    }

    private Expression parseEquality() {
        Expression left = parseComparison();
        while (check(TokenType.EQUALS) || check(TokenType.NOT_EQUALS)) {
            Token op = advance();
            skipEols();
            left = new Binary(left, op.type(), parseComparison(), op.line());
        }
        return left;
    }

    private Expression parseComparison() {
        Expression left = parseTerm();
        while (check(TokenType.LESS_THAN) || check(TokenType.GREATER_THAN) || check(TokenType.LESS_THAN_EQUALS) || check(TokenType.GREATER_THAN_EQUALS)) {
            Token op = advance();
            skipEols();
            left = new Binary(left, op.type(), parseTerm(), op.line());
        }
        return left;
    }

    private Expression parseTerm() {
        Expression left = parseFactor();
        while (check(TokenType.PLUS) || check(TokenType.MINUS)) {
            Token op = advance();
            skipEols();
            left = new Binary(left, op.type(), parseFactor(), op.line());
        }
        return left;
    }

    private Expression parseFactor() {
        Expression left = parseUnary();
        while (check(TokenType.STAR) || check(TokenType.SLASH)) {
            Token op = advance();
            skipEols();
            left = new Binary(left, op.type(), parseUnary(), op.line());
        }
        return left;
    }

    private Expression parseUnary() {
        if (check(TokenType.MINUS) || check(TokenType.NOT)) {
            Token op = advance();
            return new Unary(op.type(), parseUnary(), op.line());
        }
        return parsePostFix();
    }

    private Expression parsePostFix() {
        Expression expr = parsePrimary();
        while (true) {
            if (match(TokenType.DOT)) {
                Token member = expect(TokenType.IDENT, "Expected member name after '.'");
                expr = new MemberAccess(expr, member.lexeme(), member.line());
            } else if (check(TokenType.LPAREN)) {
                Token paren = advance();
                expr = new Call(expr, parseArguments(), paren.line());
            } else {
                return expr;
            }
        }
    }

    private List<Expression> parseArguments() {
        List<Expression> args = new ArrayList<>();
        skipEols();
        if (!check(TokenType.RPAREN)) {
            do {
                skipEols();
                args.add(parseExpression());
                skipEols();
            } while (match(TokenType.COMMA));
        }
        expect(TokenType.RPAREN, "Expected ')' after arguments");
        return args;
    }

    private Expression parsePrimary() {
        Token t = peek();
        switch (t.type()) {
            case TokenType.INT_LIT, TokenType.LONG_LIT, TokenType.DOUBLE_LIT, TokenType.FLOAT_LIT, TokenType.TRUE, TokenType.FALSE, TokenType.NULL -> {
                advance();
                return new Literal(t, t.line());
            }
            case TokenType.STRING_LIT -> {
                return parseString();
            }
            case TokenType.IDENT -> {
                advance();
                return new VariableReference(t.lexeme(), t.line());
            }
            case TokenType.LPAREN -> {
                advance();
                skipEols();
                Expression inner = parseExpression();
                skipEols();
                expect(TokenType.RPAREN, "Expected ')' after expression");
                return inner;
            }
            case TokenType.LBRACKET -> {
                advance();
                List<Expression> elements = new ArrayList<>();
                skipEols();
                if (!check(TokenType.RBRACKET)) {
                    do {
                        skipEols();
                        elements.add(parseExpression());
                        skipEols();
                    } while (match(TokenType.COMMA));
                }
                expect(TokenType.RBRACKET, "Expected ']' to close the list");
                return new ListLiteral(elements, t.line());
            }
            default -> throw error(t, "Expected expression");
        }
    }

    private Expression parseString() {
        Token first = advance();
        if (!check(TokenType.INTERP_START)) return new Literal(first, first.line());

        List<Expression> parts = new ArrayList<>();
        if (!first.lexeme().isEmpty()) parts.add(new Literal(first, first.line()));

        while (match(TokenType.INTERP_START)) {
            parts.add(parseExpression());
            expect(TokenType.INTERP_END, "Expected '}' to close string interpolation");
            Token seg = expect(TokenType.STRING_LIT, "Expected string continuation");
            if (!seg.lexeme().isEmpty()) parts.add(new Literal(seg, seg.line()));
        }
        return new InterpolatedString(parts, first.line());
    }

    private Token peek() {
        return tokens.get(current);
    }

    private Token previous() {
        return tokens.get(current - 1);
    }

    private boolean check(TokenType type) {
        return peek().type() == type;
    }

    private Token advance() {
        Token t = tokens.get(current);
        if (t.type() != TokenType.EOF) current++;
        return t;
    }

    private boolean match(TokenType type) {
        if (!check(type)) return false;
        advance();
        return true;
    }

    private Token expect(TokenType type, String message) {
        if (check(type)) return advance();
        throw error(peek(), message);
    }

    private void skipEols() {
        while (check(TokenType.EOL)) advance();
    }

    private ParseException error(Token token, String message) {
        String found = token.type() == TokenType.EOF ? "end of file" : "'" + token.lexeme() + "'";
        return new ParseException("[line " + token.line() + "] " + message + ", found " + found);
    }

    private TypeRef parseType() {
        Token type = advance();
        if (!TYPE_TOKENS.contains(type.type()) && type.type() != TokenType.IDENT) {
            throw error(type, "Expected a type");
        }
        TypeRef element = null;
        if (type.type() == TokenType.IDENT && type.lexeme().equals("list") && match(TokenType.LESS_THAN)) {
            element = parseType();
            expect(TokenType.GREATER_THAN, "Expected '>' to close 'list<'");
        }
        boolean nullable = match(TokenType.NULLABLE);
        return new TypeRef(type.lexeme(), nullable, element);
    }

    private List<Statement> parseBody(String kind) {
        skipEols();
        if (match(TokenType.LBRACE)) {
            List<Statement> body = parseBlock();
            expect(TokenType.RBRACE, "Expected '}' to close " + kind);
            return body;
        }
        List<Statement> body = parseBlock();
        expect(TokenType.END, "Expected 'end' to close " + kind);
        return body;
    }
}