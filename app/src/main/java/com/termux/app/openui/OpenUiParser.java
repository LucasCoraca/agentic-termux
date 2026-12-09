package com.termux.app.openui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Parser for OpenUI Lang (https://www.openui.com/docs/openui-lang/specification): a program is
 * one statement per line, {@code name = Expression} or {@code $state = default}; the entry is
 * the statement named {@code root}. Forward references are allowed and the last definition of a
 * name wins.
 *
 * <p>Lenient where models tend to stray: statements may span lines inside brackets, named
 * arguments ({@code gap: "l"}) and {@code //} comments are accepted, and a statement that does
 * not parse is skipped (with an error) instead of failing the whole program. While streaming,
 * the last, possibly half-written statement is ignored.
 */
public final class OpenUiParser {

    // ------------------------------------------------------------------ AST

    public abstract static class Node {
    }

    public static final class Lit extends Node {
        public final Object value; // String, Double, Boolean or null

        Lit(Object value) {
            this.value = value;
        }
    }

    public static final class Arr extends Node {
        public final List<Node> items;

        Arr(List<Node> items) {
            this.items = items;
        }
    }

    public static final class Obj extends Node {
        public final Map<String, Node> fields;

        Obj(Map<String, Node> fields) {
            this.fields = fields;
        }
    }

    public static final class Ref extends Node {
        public final String name;

        Ref(String name) {
            this.name = name;
        }
    }

    public static final class StateRef extends Node {
        public final String name; // without the $

        StateRef(String name) {
            this.name = name;
        }
    }

    /** {@code Name(args)} (component) or {@code @Name(args)} (built-in function or action). */
    public static final class Call extends Node {
        public final String name;
        public final boolean builtin;
        public final List<Node> args;
        public final Map<String, Node> named;

        Call(String name, boolean builtin, List<Node> args, Map<String, Node> named) {
            this.name = name;
            this.builtin = builtin;
            this.args = args;
            this.named = named;
        }
    }

    public static final class Member extends Node {
        public final Node target;
        public final String name;

        Member(Node target, String name) {
            this.target = target;
            this.name = name;
        }
    }

    public static final class Index extends Node {
        public final Node target;
        public final Node index;

        Index(Node target, Node index) {
            this.target = target;
            this.index = index;
        }
    }

    public static final class Unary extends Node {
        public final String op;
        public final Node operand;

        Unary(String op, Node operand) {
            this.op = op;
            this.operand = operand;
        }
    }

    public static final class Binary extends Node {
        public final String op;
        public final Node left;
        public final Node right;

        Binary(String op, Node left, Node right) {
            this.op = op;
            this.left = left;
            this.right = right;
        }
    }

    public static final class Ternary extends Node {
        public final Node cond;
        public final Node then;
        public final Node otherwise;

        Ternary(Node cond, Node then, Node otherwise) {
            this.cond = cond;
            this.then = then;
            this.otherwise = otherwise;
        }
    }

    /** A parsed program. */
    public static final class Program {
        /** Statements by name, in order of first definition (the last definition wins). */
        public final Map<String, Node> statements = new LinkedHashMap<>();
        /** {@code $name = default} declarations, by name without the $. */
        public final Map<String, Node> state = new LinkedHashMap<>();
        public final List<String> errors = new ArrayList<>();

        /** The entry statement: {@code root}, else the first statement that is a component call. */
        public String entry() {
            if (statements.containsKey("root")) {
                return "root";
            }
            for (Map.Entry<String, Node> e : statements.entrySet()) {
                if (e.getValue() instanceof Call && !((Call) e.getValue()).builtin) {
                    return e.getKey();
                }
            }
            return null;
        }
    }

    // ------------------------------------------------------------------ tokens

    private static final int T_IDENT = 1, T_STATE = 2, T_AT = 3, T_STRING = 4, T_NUMBER = 5,
            T_PUNCT = 6, T_NEWLINE = 7, T_EOF = 8;

    private static final class Token {
        final int type;
        final String text;
        final Object value;

        Token(int type, String text, Object value) {
            this.type = type;
            this.text = text;
            this.value = value;
        }

        boolean is(String punct) {
            return type == T_PUNCT && text.equals(punct);
        }

        @Override
        public String toString() {
            return type == T_NEWLINE ? "end of line" : type == T_EOF ? "end of program" : "'" + text + "'";
        }
    }

    private static final Pattern STATEMENT_START = Pattern.compile("^\\s*\\$?[A-Za-z_][A-Za-z0-9_]*\\s*=(?!=).*");

    private final List<Token> mTokens;
    private int mPos;

    private OpenUiParser(List<Token> tokens) {
        mTokens = tokens;
    }

    /**
     * Parses a program.
     *
     * @param streaming true while the text is still arriving: the last line is not complete yet,
     *                  so it is left out, and errors are not reported.
     */
    public static Program parse(String source, boolean streaming) {
        String text = source == null ? "" : source.replace("\r\n", "\n");
        if (streaming) {
            int nl = text.lastIndexOf('\n');
            text = nl < 0 ? "" : text.substring(0, nl + 1);
        }
        Program program = new Program();
        OpenUiParser parser;
        try {
            parser = new OpenUiParser(tokenize(text));
        } catch (RuntimeException e) {
            program.errors.add(e.getMessage());
            return program;
        }
        parser.statements(program, streaming);
        if (streaming) {
            program.errors.clear();
        }
        return program;
    }

    private void statements(Program program, boolean streaming) {
        while (peek().type != T_EOF) {
            if (peek().type == T_NEWLINE) {
                mPos++;
                continue;
            }
            int start = mPos;
            try {
                Token name = next();
                if (name.type != T_IDENT && name.type != T_STATE) {
                    throw error("expected a statement name, found " + name);
                }
                if (!next().is("=")) {
                    throw error("expected '=' after " + name.text);
                }
                Node value = expression();
                Token end = peek();
                if (end.type != T_NEWLINE && end.type != T_EOF) {
                    throw error("unexpected " + end + " after the value of " + name.text);
                }
                if (name.type == T_STATE) {
                    program.state.put(name.text, value);
                } else {
                    // A deliberate "name = null" (incremental editing) removes the statement.
                    program.statements.remove(name.text);
                    program.statements.put(name.text, value);
                }
            } catch (ParseError e) {
                program.errors.add("line " + lineOf(start) + ": " + e.getMessage());
                while (peek().type != T_NEWLINE && peek().type != T_EOF) {
                    mPos++;
                }
            }
        }
    }

    private int lineOf(int tokenIndex) {
        int line = 1;
        for (int i = 0; i < tokenIndex && i < mTokens.size(); i++) {
            if (mTokens.get(i).type == T_NEWLINE) {
                line++;
            }
        }
        return line;
    }

    // ------------------------------------------------------------------ expressions

    private Node expression() {
        Node cond = binary(0);
        if (peek().is("?")) {
            mPos++;
            Node then = expression();
            expect(":");
            Node otherwise = expression();
            return new Ternary(cond, then, otherwise);
        }
        return cond;
    }

    private static final String[][] LEVELS = {
            {"||"}, {"&&"}, {"==", "!="}, {"<", ">", "<=", ">="}, {"+", "-"}, {"*", "/", "%"}};

    private Node binary(int level) {
        if (level == LEVELS.length) {
            return unary();
        }
        Node left = binary(level + 1);
        while (true) {
            Token t = peek();
            String op = null;
            if (t.type == T_PUNCT) {
                for (String candidate : LEVELS[level]) {
                    if (t.text.equals(candidate)) {
                        op = candidate;
                    }
                }
            }
            if (op == null) {
                return left;
            }
            mPos++;
            left = new Binary(op, left, binary(level + 1));
        }
    }

    private Node unary() {
        if (peek().is("!") || peek().is("-")) {
            String op = next().text;
            return new Unary(op, unary());
        }
        return postfix(primary());
    }

    private Node postfix(Node node) {
        while (true) {
            if (peek().is(".")) {
                mPos++;
                Token name = next();
                if (name.type != T_IDENT) {
                    throw error("expected a field name after '.'");
                }
                node = new Member(node, name.text);
            } else if (peek().is("[")) {
                mPos++;
                Node index = expression();
                expect("]");
                node = new Index(node, index);
            } else {
                return node;
            }
        }
    }

    private Node primary() {
        Token t = next();
        switch (t.type) {
            case T_NUMBER:
            case T_STRING:
                return new Lit(t.value);
            case T_STATE:
                return new StateRef(t.text);
            case T_AT: {
                expect("(");
                Call call = arguments(t.text, true);
                return call;
            }
            case T_IDENT:
                switch (t.text) {
                    case "true":
                        return new Lit(Boolean.TRUE);
                    case "false":
                        return new Lit(Boolean.FALSE);
                    case "null":
                        return new Lit(null);
                    default:
                        if (peek().is("(")) {
                            mPos++;
                            return arguments(t.text, false);
                        }
                        return new Ref(t.text);
                }
            case T_PUNCT:
                if (t.text.equals("(")) {
                    Node inner = expression();
                    expect(")");
                    return inner;
                }
                if (t.text.equals("[")) {
                    List<Node> items = new ArrayList<>();
                    while (!peek().is("]")) {
                        items.add(expression());
                        if (!peek().is("]")) {
                            expect(",");
                        }
                    }
                    mPos++;
                    return new Arr(items);
                }
                if (t.text.equals("{")) {
                    Map<String, Node> fields = new LinkedHashMap<>();
                    while (!peek().is("}")) {
                        Token key = next();
                        if (key.type != T_IDENT && key.type != T_STRING) {
                            throw error("expected a field name, found " + key);
                        }
                        expect(":");
                        fields.put(key.type == T_STRING ? (String) key.value : key.text, expression());
                        if (!peek().is("}")) {
                            expect(",");
                        }
                    }
                    mPos++;
                    return new Obj(fields);
                }
                throw error("unexpected " + t);
            default:
                throw error("unexpected " + t);
        }
    }

    /** Arguments after "(": positional, or named ({@code name: value}) for lenience. */
    private Call arguments(String name, boolean builtin) {
        List<Node> args = new ArrayList<>();
        Map<String, Node> named = new LinkedHashMap<>();
        while (!peek().is(")")) {
            if (peek().type == T_IDENT && peekAt(1).is(":")) {
                String key = next().text;
                mPos++;
                named.put(key, expression());
            } else {
                args.add(expression());
            }
            if (!peek().is(")")) {
                expect(",");
            }
        }
        mPos++;
        return new Call(name, builtin, args, named.isEmpty() ? Collections.<String, Node>emptyMap() : named);
    }

    private void expect(String punct) {
        Token t = next();
        if (!t.is(punct)) {
            throw error("expected '" + punct + "', found " + t);
        }
    }

    private Token peek() {
        return peekAt(0);
    }

    private Token peekAt(int ahead) {
        int i = Math.min(mPos + ahead, mTokens.size() - 1);
        return mTokens.get(i);
    }

    private Token next() {
        Token t = peek();
        if (t.type != T_EOF) {
            mPos++;
        }
        if (t.type == T_EOF || t.type == T_NEWLINE) {
            // Ran into the end of the statement: report it, but do not consume the newline.
            if (t.type == T_NEWLINE) {
                mPos--;
            }
        }
        return t;
    }

    private static final class ParseError extends RuntimeException {
        ParseError(String message) {
            super(message);
        }
    }

    private static ParseError error(String message) {
        return new ParseError(message);
    }

    // ------------------------------------------------------------------ lexer

    /**
     * Splits the source into tokens. Line breaks end statements only outside brackets, except that
     * a line that starts a new statement ({@code name = ...}) always does, so one unbalanced
     * bracket cannot swallow the rest of the program.
     */
    static List<Token> tokenize(String src) {
        List<Token> out = new ArrayList<>();
        int depth = 0;
        int i = 0;
        int n = src.length();
        boolean lineStart = true;
        while (i < n) {
            char c = src.charAt(i);
            if (lineStart) {
                lineStart = false;
                int eol = src.indexOf('\n', i);
                String line = src.substring(i, eol < 0 ? n : eol);
                if (depth > 0 && STATEMENT_START.matcher(line).matches()) {
                    depth = 0;
                    out.add(new Token(T_NEWLINE, "\n", null));
                }
            }
            if (c == '\n') {
                if (depth == 0) {
                    out.add(new Token(T_NEWLINE, "\n", null));
                }
                lineStart = true;
                i++;
            } else if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '#' && (out.isEmpty() || out.get(out.size() - 1).type == T_NEWLINE)) {
                while (i < n && src.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '"' || c == '\'' || c == '“') {
                char close = c == '“' ? '”' : c;
                StringBuilder s = new StringBuilder();
                i++;
                while (i < n && src.charAt(i) != close) {
                    char d = src.charAt(i);
                    if (d == '\\' && i + 1 < n) {
                        char e = src.charAt(++i);
                        switch (e) {
                            case 'n': s.append('\n'); break;
                            case 't': s.append('\t'); break;
                            case 'r': break;
                            case 'u':
                                if (i + 4 < n) {
                                    try {
                                        s.append((char) Integer.parseInt(src.substring(i + 1, i + 5), 16));
                                        i += 4;
                                        break;
                                    } catch (NumberFormatException ignored) {
                                    }
                                }
                                s.append('u');
                                break;
                            default: s.append(e);
                        }
                    } else if (d == '\n') {
                        break; // Unterminated string: stop at the end of the line.
                    } else {
                        s.append(d);
                    }
                    i++;
                }
                if (i < n && src.charAt(i) == close) {
                    i++;
                }
                out.add(new Token(T_STRING, s.toString(), s.toString()));
            } else if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(src.charAt(i + 1)))) {
                int start = i;
                while (i < n && (Character.isDigit(src.charAt(i)) || src.charAt(i) == '.' || src.charAt(i) == '_')) {
                    i++;
                }
                if (i < n && (src.charAt(i) == 'e' || src.charAt(i) == 'E')) {
                    int save = i++;
                    if (i < n && (src.charAt(i) == '+' || src.charAt(i) == '-')) {
                        i++;
                    }
                    if (i < n && Character.isDigit(src.charAt(i))) {
                        while (i < n && Character.isDigit(src.charAt(i))) {
                            i++;
                        }
                    } else {
                        i = save;
                    }
                }
                String num = src.substring(start, i).replace("_", "");
                double value;
                try {
                    value = Double.parseDouble(num);
                } catch (NumberFormatException e) {
                    value = 0;
                }
                out.add(new Token(T_NUMBER, num, value));
            } else if (c == '$' || c == '@' || Character.isLetter(c) || c == '_') {
                int start = c == '$' || c == '@' ? i + 1 : i;
                int j = start;
                while (j < n && (Character.isLetterOrDigit(src.charAt(j)) || src.charAt(j) == '_')) {
                    j++;
                }
                String word = src.substring(start, j);
                if (word.isEmpty()) {
                    out.add(new Token(T_PUNCT, String.valueOf(c), null));
                    i++;
                    continue;
                }
                out.add(new Token(c == '$' ? T_STATE : c == '@' ? T_AT : T_IDENT, word, null));
                i = j;
            } else {
                String two = i + 1 < n ? src.substring(i, i + 2) : "";
                String op;
                if (two.equals("==") || two.equals("!=") || two.equals("<=") || two.equals(">=")
                        || two.equals("&&") || two.equals("||")) {
                    op = two;
                } else {
                    op = String.valueOf(c);
                }
                if (op.equals("(") || op.equals("[") || op.equals("{")) {
                    depth++;
                } else if (op.equals(")") || op.equals("]") || op.equals("}")) {
                    depth = Math.max(0, depth - 1);
                }
                out.add(new Token(T_PUNCT, op, null));
                i += op.length();
            }
        }
        out.add(new Token(T_EOF, "", null));
        return out;
    }
}
