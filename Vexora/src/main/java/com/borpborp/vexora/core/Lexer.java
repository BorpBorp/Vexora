package com.borpborp.vexora.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

public final class Lexer {
    public enum TokenType {
        ON, FUNCTION, LOCAL, IF, THEN, RETURN, TRUE, FALSE, INT, DOUBLE, FLOAT, STRING, BOOLEAN, LPAREN, RPAREN, COMMA, PLUS,
        MINUS, STAR, SLASH, EOF, EOL, END, RBRACE, LBRACE, DOT, ASSIGN, ELSE, INT_LIT, DOUBLE_LIT, FLOAT_LIT, STRING_LIT, IDENT,
        INTERP_START, INTERP_END, EQUALS, LESS_THAN, GREATER_THAN, OR, AND, NOT, GREATER_THAN_EQUALS, LESS_THAN_EQUALS, NOT_EQUALS,
        NULLABLE, COLON, NULL, DELAY, WHILE, FOR, DO, BREAK, CONTINUE, LONG, LONG_LIT, IN, LBRACKET, RBRACKET, STRUCT, USE, AS
    }

    public enum LexerState {
        NORMAL,
        IN_STRING,
        IN_BLOCK_COMMENT,
        IN_INTERP_EXPR
    }

    private static final Map<String, TokenType> KEYWORDS = Map.ofEntries(
        Map.entry("on", TokenType.ON),
        Map.entry("function", TokenType.FUNCTION),
        Map.entry("local", TokenType.LOCAL),
        Map.entry("if", TokenType.IF),
        Map.entry("then", TokenType.THEN),
        Map.entry("else", TokenType.ELSE),
        Map.entry("return", TokenType.RETURN),
        Map.entry("true", TokenType.TRUE),
        Map.entry("false", TokenType.FALSE),
        Map.entry("end", TokenType.END),
        Map.entry("int", TokenType.INT),
        Map.entry("long", TokenType.LONG),
        Map.entry("double", TokenType.DOUBLE),
        Map.entry("float", TokenType.FLOAT),
        Map.entry("string", TokenType.STRING),
        Map.entry("bool", TokenType.BOOLEAN),
        Map.entry("and", TokenType.AND),
        Map.entry("or", TokenType.OR),
        Map.entry("not", TokenType.NOT),
        Map.entry("is", TokenType.EQUALS),
        Map.entry("null", TokenType.NULL),
        Map.entry("delay", TokenType.DELAY),
        Map.entry("while", TokenType.WHILE),
        Map.entry("for", TokenType.FOR),
        Map.entry("do", TokenType.DO),
        Map.entry("break", TokenType.BREAK),
        Map.entry("continue", TokenType.CONTINUE),
        Map.entry("in", TokenType.IN),
        Map.entry("struct", TokenType.STRUCT),
        Map.entry("use", TokenType.USE),
        Map.entry("as", TokenType.AS)
    );

    public record Token(TokenType type, String lexeme, int line) {}

    private final String source;
    private int pos = 0;
    private int line = 1;
    private LexerState state = LexerState.NORMAL;
    private final Deque<Integer> interpDepths = new ArrayDeque<>();

    public Lexer(String source) {
        this.source = source;
    }

    private boolean isAtEnd() {
        return pos >= source.length();
    }

    private char peek() {
        return isAtEnd() ? '\0' : source.charAt(pos);
    }

    private char peekNext() {
        return (pos + 1 >= source.length()) ? '\0' : source.charAt(pos + 1);
    }

    private char advance() {
        if (isAtEnd()) return '\0';
        char character = source.charAt(pos++);
        if (character == '\n') line++;
        return character;
    }

    // Temporary deprecation until used
    //private boolean match(char expected) {
    //    if (isAtEnd() || source.charAt(pos) != expected) return false;
    //    pos++;
    //    if (expected == '\n') line++;
    //    return true;
    //}

    public List<Token> tokenize() {
        List<Token> tokens = new ArrayList<>();

        while (!isAtEnd()) {
            switch(state) {
                case NORMAL -> scanNormal(tokens);
                case IN_STRING -> scanString(tokens);
                case IN_BLOCK_COMMENT -> scanBlockComment();
                case IN_INTERP_EXPR -> scanInterpExpr(tokens);
            }
        }

        if (state == LexerState.IN_STRING || state == LexerState.IN_BLOCK_COMMENT || state == LexerState.IN_INTERP_EXPR) {
            throw new IllegalStateException("Unterminated state " + state + " at line " + line);
        }

        tokens.add(new Token(TokenType.EOF, "", line));

        pos = 0;
        line = 1;
        state = LexerState.NORMAL;

        return tokens;
    }

    private void scanNormal(List<Token> tokens) {
        char character = peek();
        int tokenLine = line;

        if (character == ' ' || character == '\t' || character == '\r') {
            advance();
            return;
        }
        if (character == '\n') {
            advance();
            tokens.add(new Token(TokenType.EOL, "\\n", tokenLine));
            return;
        }

        if (character == '/' && peekNext() == '/') {
            advance();
            advance();
            while (!isAtEnd() && peek() != '\n') {
                advance();
            }

            return;
        }

        if (character == '/' && peekNext() == '*') {
            advance();
            advance();
            state = LexerState.IN_BLOCK_COMMENT;
            return;
        }

        if (character == '"') {
            advance();
            state = LexerState.IN_STRING;
            return;
        }

        if (Helpers.isAsciiDigit(character)) {
            scanNumber(tokens, tokenLine);
            return;
        }

        if (Helpers.isAsciiLetter(character) || character == '_') {
            scanIdentifierOrKeyword(tokens, tokenLine);
            return;
        }

        if (character == '=' && peekNext() == '=') {
            advance();
            advance();
            tokens.add(new Token(TokenType.EQUALS, "==", tokenLine));
            return;
        }

        if (character == '>' && peekNext() == '=') {
            advance();
            advance();
            tokens.add(new Token(TokenType.GREATER_THAN_EQUALS, ">=", tokenLine));
            return;
        }

        if (character == '<' && peekNext() == '=') {
            advance();
            advance();
            tokens.add(new Token(TokenType.LESS_THAN_EQUALS, "<=", tokenLine));
            return;
        }

        if (character == '&' && peekNext() == '&') {
            advance();
            advance();
            tokens.add(new Token(TokenType.AND, "&&", tokenLine));
            return;
        }

        if (character == '|' && peekNext() == '|') {
            advance();
            advance();
            tokens.add(new Token(TokenType.OR, "||", tokenLine));
            return;
        }

        if (character == '~' && peekNext() == '=') {
            advance();
            advance();
            tokens.add(new Token(TokenType.NOT_EQUALS, "~=", tokenLine));
            return;
        }

        if (character == '!' && peekNext() == '=') {
            advance();
            advance();
            tokens.add(new Token(TokenType.NOT_EQUALS, "!=", tokenLine));
            return;
        }

        advance();
        TokenType single = switch (character) {
            case '(' -> TokenType.LPAREN;
            case ')' -> TokenType.RPAREN;
            case '{' -> TokenType.LBRACE;
            case '}' -> TokenType.RBRACE;
            case ',' -> TokenType.COMMA;
            case '.' -> TokenType.DOT;
            case '+' -> TokenType.PLUS;
            case '-' -> TokenType.MINUS;
            case '*' -> TokenType.STAR;
            case '/' -> TokenType.SLASH;
            case '=' -> TokenType.ASSIGN;
            case '>' -> TokenType.GREATER_THAN;
            case '<' -> TokenType.LESS_THAN;
            case '!' -> TokenType.NOT;
            case '~' -> TokenType.NOT;
            case '?' -> TokenType.NULLABLE;
            case ':' -> TokenType.COLON;
            case '[' -> TokenType.LBRACKET;
            case ']' -> TokenType.RBRACKET;
            default -> throw new IllegalStateException("Unexpected character '" + character + "' at line " + tokenLine);
        };
        tokens.add(new Token(single, String.valueOf(character), tokenLine));
    }

    private void scanString(List<Token> tokens) {
        int startLine = line;
        StringBuilder sb = new StringBuilder();

        while (!isAtEnd()) {
            char c = peek();

            if (c == '"') {
                advance();
                tokens.add(new Token(TokenType.STRING_LIT, sb.toString(), startLine));
                state = interpDepths.isEmpty() ? LexerState.NORMAL : LexerState.IN_INTERP_EXPR;
                return;
            }

            if (c == '$' && peekNext() == '{') {
                tokens.add(new Token(TokenType.STRING_LIT, sb.toString(), startLine));
                sb.setLength(0);
                advance();
                advance();
                tokens.add(new Token(TokenType.INTERP_START, "${", startLine));
                interpDepths.push(1);
                state = LexerState.IN_INTERP_EXPR;
                return;
            }

            if (c == '\\') {
                advance();
                if (isAtEnd()) {
                    throw new IllegalStateException("Unterminated escape in string at line " + line);
                }
                char esc = advance();
                switch (esc) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '$' -> sb.append('$');
                    default -> throw new IllegalStateException("Unknown escape sequence at line " + line);
                }
                continue;
            }

            sb.append(advance());
        }

        throw new IllegalStateException("Unterminated string literal at line " + startLine);
    }

    private void scanNumber(List<Token> tokens, int tokenLine) {
        StringBuilder sb = new StringBuilder();
        boolean isDecimal = false;

        while (!isAtEnd() && Helpers.isAsciiDigit(peek())) {
            sb.append(advance());
        }

        if (!isAtEnd() && peek() == '.' && Helpers.isAsciiDigit(peekNext())) {
            isDecimal = true;
            sb.append(advance());
            while (!isAtEnd() && Helpers.isAsciiDigit(peek())) {
                sb.append(advance());
            }
        }
        
        char c = peek();
        boolean suffixed = (c == 'f' || c == 'F' || c == 'd' || c == 'D')
                && !(Helpers.isAsciiLetterOrDigit(peekNext()) || peekNext() == '_');

        boolean longSuffix = !isDecimal && (c == 'l' || c == 'L')
                && !(Helpers.isAsciiLetterOrDigit(peekNext()) || peekNext() == '_');

        if (suffixed) {
            sb.append(advance());
            TokenType t = (c == 'f' || c == 'F') ? TokenType.FLOAT_LIT : TokenType.DOUBLE_LIT;
            tokens.add(new Token(t, sb.toString(), tokenLine));
        } else if (longSuffix) {
            advance();
            tokens.add(new Token(TokenType.LONG_LIT, sb.toString(), tokenLine));
        } else if (Helpers.isAsciiLetter(c) || c == '_') {
            throw new IllegalStateException("Invalid number literal '" + sb + c + "' at line " + tokenLine);
        } else if (isDecimal) {
            tokens.add(new Token(TokenType.DOUBLE_LIT, sb.toString(), tokenLine));
        } else {
            tokens.add(new Token(TokenType.INT_LIT, sb.toString(), tokenLine));
        }
    }

    private void scanIdentifierOrKeyword(List<Token> tokens, int tokenLine) {
        StringBuilder sb = new StringBuilder();
        while (!isAtEnd() && (Helpers.isAsciiLetterOrDigit(peek()) || peek() == '_')) {
            sb.append(advance());
        }
        String text = sb.toString();
        TokenType type = KEYWORDS.getOrDefault(text, TokenType.IDENT);
        tokens.add(new Token(type, text, tokenLine));
    }

    private void scanBlockComment() {
        while (!isAtEnd() && !(peek() == '*' && peekNext() == '/')) {
            advance();
        }

        if (isAtEnd()) {
            throw new IllegalStateException("Unterminated block comment at line " + line);
        }

        advance();
        advance();
        state = interpDepths.isEmpty() ? LexerState.NORMAL : LexerState.IN_INTERP_EXPR;
    }

    private void scanInterpExpr(List<Token> tokens) {
        if (isAtEnd()) {
            throw new IllegalStateException("Unterminated string interpolation at line " + line);
        }

        char c = peek();
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
            advance();
            return;
        }

        if (c == '{') {
            int tokenLine = line;
            advance();
            interpDepths.push(interpDepths.pop() + 1);
            tokens.add(new Token(TokenType.LBRACE, "{", tokenLine));
            return;
        }

        if (c == '}') {
            int tokenLine = line;
            advance();
            int depth = interpDepths.pop() - 1;
            if (depth == 0) {
                tokens.add(new Token(TokenType.INTERP_END, "}", tokenLine));
                state = LexerState.IN_STRING;
            } else {
                interpDepths.push(depth);
                tokens.add(new Token(TokenType.RBRACE, "}", tokenLine));
            }
            return;
        }

        scanNormal(tokens);
    }
}
