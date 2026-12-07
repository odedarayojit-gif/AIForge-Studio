package com.aiforge.backend.util;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Deterministic, sandboxed mathematical expression tokenizer, AST parser, and evaluator.
 * Never uses dynamic code execution, eval, ScriptEngine, or shell commands.
 */
public final class MathEngine {

    public static final int MAX_EXPRESSION_LENGTH = 512;
    public static final int MAX_TOKEN_COUNT = 160;
    public static final int MAX_AST_DEPTH = 32;
    public static final int MAX_OPERAND_DIGITS = 100;
    public static final int MAX_FACTORIAL_INPUT = 500;
    public static final int MAX_FIBONACCI_INPUT = 2000;
    public static final int MAX_EXPONENT = 1000;
    public static final int MAX_VARIADIC_ARGS = 256;
    public static final MathContext DEFAULT_MATH_CONTEXT = new MathContext(34, RoundingMode.HALF_UP);

    private MathEngine() {
    }

    public record MathEvaluationResult(
            boolean success,
            String status,
            String normalizedExpression,
            String exactResult,
            String decimalResult,
            int precision,
            List<String> steps,
            String error
    ) {
        public String toFormattedAnswer() {
            if (!success) {
                return "Calculation error (" + status + "): " + (error != null ? error : "Invalid mathematical input.");
            }
            StringBuilder sb = new StringBuilder();
            sb.append("Expression: ").append(normalizedExpression);
            if (exactResult != null && !exactResult.isBlank()) {
                sb.append("\nExact Result: ").append(exactResult);
            }
            if (decimalResult != null && !decimalResult.isBlank() && !decimalResult.equals(exactResult)) {
                sb.append("\nDecimal Result (precision ").append(precision).append("): ").append(decimalResult);
            }
            if (steps != null && !steps.isEmpty()) {
                sb.append("\n\nComputational Steps:");
                for (int i = 0; i < steps.size(); i++) {
                    sb.append("\n").append(i + 1).append(". ").append(steps.get(i));
                }
            }
            return sb.toString();
        }
    }

    public static MathEvaluationResult evaluate(String expression) {
        if (expression == null || expression.isBlank()) {
            return failure("", "invalid_expression", "Expression must not be empty.");
        }
        String trimmed = expression.trim();
        if (trimmed.length() > MAX_EXPRESSION_LENGTH) {
            return failure(trimmed, "resource_limit_exceeded",
                    "Expression exceeds maximum length of " + MAX_EXPRESSION_LENGTH + " characters.");
        }

        try {
            List<Token> tokens = tokenize(trimmed);
            if (tokens.size() > MAX_TOKEN_COUNT) {
                return failure(trimmed, "resource_limit_exceeded",
                        "Expression exceeds maximum token count of " + MAX_TOKEN_COUNT + ".");
            }

            Parser parser = new Parser(tokens);
            AstNode root = parser.parseExpression(0);
            parser.expectEnd();

            List<String> steps = new ArrayList<>();
            Value value = root.eval(steps);

            String exact = value.exactString();
            String decimal = value.decimalString();

            return new MathEvaluationResult(
                    true,
                    "computed",
                    trimmed,
                    exact,
                    decimal,
                    DEFAULT_MATH_CONTEXT.getPrecision(),
                    List.copyOf(steps),
                    null
            );
        } catch (ResourceLimitException ex) {
            return failure(trimmed, "resource_limit_exceeded", ex.getMessage());
        } catch (ArithmeticException ex) {
            return failure(trimmed, "arithmetic_error", ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return failure(trimmed, "invalid_expression", ex.getMessage());
        }
    }

    private static MathEvaluationResult failure(String expr, String status, String message) {
        return new MathEvaluationResult(
                false,
                status,
                expr,
                null,
                null,
                DEFAULT_MATH_CONTEXT.getPrecision(),
                List.of(),
                message
        );
    }

    // =========================================================
    // VALUE REPRESENTATION (EXACT BIGINTEGER OR BIGDECIMAL)
    // =========================================================

    private static final class Value {
        private final BigInteger integerValue;
        private final BigDecimal decimalValue;

        private Value(BigInteger integerValue, BigDecimal decimalValue) {
            this.integerValue = integerValue;
            this.decimalValue = decimalValue;
        }

        static Value ofInteger(BigInteger v) {
            return new Value(v, new BigDecimal(v));
        }

        static Value ofDecimal(BigDecimal v) {
            BigDecimal stripped = v.compareTo(BigDecimal.ZERO) == 0
                    ? BigDecimal.ZERO
                    : v.stripTrailingZeros();
            return new Value(null, stripped);
        }

        boolean isExactInteger() {
            return integerValue != null;
        }

        BigInteger asExactInteger(String context) {
            if (integerValue != null) {
                return integerValue;
            }
            try {
                return decimalValue.toBigIntegerExact();
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException(context + " requires an integer value, got: " + decimalString());
            }
        }

        int asBoundedInt(String context, int min, int max) {
            BigInteger bi = asExactInteger(context);
            if (bi.compareTo(BigInteger.valueOf(min)) < 0 || bi.compareTo(BigInteger.valueOf(max)) > 0) {
                if (bi.signum() < 0 && min == 0) {
                    throw new IllegalArgumentException(context + " input must be non-negative: " + bi);
                }
                throw new ResourceLimitException(
                        context + " input " + bi + " exceeds allowed range [" + min + ", " + max + "]."
                );
            }
            return bi.intValueExact();
        }

        BigDecimal asDecimal() {
            return decimalValue;
        }

        String exactString() {
            if (integerValue != null) {
                return integerValue.toString();
            }
            if (decimalValue.scale() <= 0) {
                try {
                    return decimalValue.toBigIntegerExact().toString();
                } catch (ArithmeticException ignored) {
                    return decimalValue.toPlainString();
                }
            }
            return decimalValue.toPlainString();
        }

        String decimalString() {
            return decimalValue.toPlainString();
        }

        @Override
        public String toString() {
            return exactString();
        }
    }

    // =========================================================
    // TOKENIZER
    // =========================================================

    private enum TokenType {
        NUMBER, IDENTIFIER, PLUS, MINUS, STAR, SLASH, PERCENT, CARET, LPAREN, RPAREN, COMMA, EOF
    }

    private record Token(TokenType type, String text) {
    }

    private static List<Token> tokenize(String input) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        int n = input.length();
        while (i < n) {
            char c = input.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (Character.isDigit(c) || c == '.') {
                int start = i;
                boolean seenDot = (c == '.');
                i++;
                while (i < n) {
                    char ch = input.charAt(i);
                    if (Character.isDigit(ch)) {
                        i++;
                    } else if (ch == '.' && !seenDot) {
                        seenDot = true;
                        i++;
                    } else {
                        break;
                    }
                }
                String num = input.substring(start, i);
                if (num.equals(".")) {
                    throw new IllegalArgumentException("Malformed numeric literal '.'");
                }
                String digitsOnly = num.replace(".", "");
                if (digitsOnly.length() > MAX_OPERAND_DIGITS) {
                    throw new ResourceLimitException(
                            "Numeric literal exceeds maximum length of " + MAX_OPERAND_DIGITS + " digits."
                    );
                }
                tokens.add(new Token(TokenType.NUMBER, num));
                continue;
            }
            if (Character.isLetter(c) || c == '_') {
                int start = i;
                i++;
                while (i < n && (Character.isLetterOrDigit(input.charAt(i)) || input.charAt(i) == '_')) {
                    i++;
                }
                tokens.add(new Token(TokenType.IDENTIFIER, input.substring(start, i).toLowerCase(Locale.ROOT)));
                continue;
            }
            switch (c) {
                case '+' -> tokens.add(new Token(TokenType.PLUS, "+"));
                case '-' -> tokens.add(new Token(TokenType.MINUS, "-"));
                case '*' -> tokens.add(new Token(TokenType.STAR, "*"));
                case '/' -> tokens.add(new Token(TokenType.SLASH, "/"));
                case '%' -> tokens.add(new Token(TokenType.PERCENT, "%"));
                case '^' -> tokens.add(new Token(TokenType.CARET, "^"));
                case '(' -> tokens.add(new Token(TokenType.LPAREN, "("));
                case ')' -> tokens.add(new Token(TokenType.RPAREN, ")"));
                case ',' -> tokens.add(new Token(TokenType.COMMA, ","));
                default -> throw new IllegalArgumentException("Unsupported character in expression: '" + c + "'");
            }
            i++;
        }
        tokens.add(new Token(TokenType.EOF, ""));
        return tokens;
    }

    // =========================================================
    // RECURSIVE-DESCENT PARSER (WITH EXPLICIT DEPTH GUARD)
    // =========================================================

    private static final class Parser {
        private final List<Token> tokens;
        private int pos = 0;

        Parser(List<Token> tokens) {
            this.tokens = tokens;
        }

        Token peek() {
            return tokens.get(pos);
        }

        Token consume() {
            return tokens.get(pos++);
        }

        void expectEnd() {
            if (peek().type != TokenType.EOF) {
                throw new IllegalArgumentException("Unexpected token: '" + peek().text + "'");
            }
        }

        private void checkDepth(int depth) {
            if (depth > MAX_AST_DEPTH) {
                throw new ResourceLimitException("Expression nesting exceeds maximum depth of " + MAX_AST_DEPTH + ".");
            }
        }

        AstNode parseExpression(int depth) {
            checkDepth(depth);
            AstNode left = parseTerm(depth + 1);
            while (peek().type == TokenType.PLUS || peek().type == TokenType.MINUS) {
                Token op = consume();
                AstNode right = parseTerm(depth + 1);
                left = new BinaryNode(op.type, op.text, left, right);
            }
            return left;
        }

        private AstNode parseTerm(int depth) {
            checkDepth(depth);
            AstNode left = parseUnary(depth + 1);
            while (peek().type == TokenType.STAR
                    || peek().type == TokenType.SLASH
                    || isModuloPercent()) {
                Token op = consume();
                AstNode right = parseUnary(depth + 1);
                left = new BinaryNode(op.type, op.text, left, right);
            }
            return left;
        }

        private boolean isModuloPercent() {
            if (peek().type != TokenType.PERCENT) {
                return false;
            }
            TokenType nextType = (pos + 1 < tokens.size()) ? tokens.get(pos + 1).type : TokenType.EOF;
            return nextType == TokenType.NUMBER
                    || nextType == TokenType.IDENTIFIER
                    || nextType == TokenType.LPAREN
                    || nextType == TokenType.PLUS
                    || nextType == TokenType.MINUS;
        }

        private AstNode parseUnary(int depth) {
            checkDepth(depth);
            if (peek().type == TokenType.PLUS) {
                consume();
                return parseUnary(depth + 1);
            }
            if (peek().type == TokenType.MINUS) {
                consume();
                return new UnaryNegateNode(parseUnary(depth + 1));
            }
            return parsePower(depth + 1);
        }

        private AstNode parsePower(int depth) {
            checkDepth(depth);
            AstNode base = parsePostfix(depth + 1);
            if (peek().type == TokenType.CARET) {
                consume();
                AstNode exponent = parseUnary(depth + 1);
                return new BinaryNode(TokenType.CARET, "^", base, exponent);
            }
            return base;
        }

        private AstNode parsePostfix(int depth) {
            checkDepth(depth);
            AstNode node = parsePrimary(depth + 1);
            while (peek().type == TokenType.PERCENT && !isModuloPercent()) {
                consume();
                node = new PercentPostfixNode(node);
            }
            return node;
        }

        private AstNode parsePrimary(int depth) {
            checkDepth(depth);
            Token tok = peek();
            if (tok.type == TokenType.NUMBER) {
                consume();
                return new NumberNode(tok.text);
            }
            if (tok.type == TokenType.IDENTIFIER) {
                consume();
                String name = tok.text;
                if (peek().type == TokenType.LPAREN) {
                    consume();
                    List<AstNode> args = new ArrayList<>();
                    if (peek().type != TokenType.RPAREN) {
                        args.add(parseExpression(depth + 1));
                        while (peek().type == TokenType.COMMA) {
                            consume();
                            if (args.size() >= MAX_VARIADIC_ARGS) {
                                throw new ResourceLimitException(
                                        "Function '" + name + "' exceeds maximum argument count of " + MAX_VARIADIC_ARGS + "."
                                );
                            }
                            args.add(parseExpression(depth + 1));
                        }
                    }
                    if (peek().type != TokenType.RPAREN) {
                        throw new IllegalArgumentException("Expected ')' after arguments to '" + name + "'");
                    }
                    consume();
                    return new FunctionNode(name, args);
                }
                if ("pi".equals(name)) {
                    return new ConstantNode("pi", new BigDecimal("3.1415926535897932384626433832795029"));
                }
                if ("e".equals(name)) {
                    return new ConstantNode("e", new BigDecimal("2.7182818284590452353602874713526625"));
                }
                throw new IllegalArgumentException("Unknown identifier or missing '(': '" + name + "'");
            }
            if (tok.type == TokenType.LPAREN) {
                consume();
                AstNode inner = parseExpression(depth + 1);
                if (peek().type != TokenType.RPAREN) {
                    throw new IllegalArgumentException("Mismatched parentheses: missing ')'");
                }
                consume();
                return inner;
            }
            throw new IllegalArgumentException("Unexpected token in expression: '" + tok.text + "'");
        }
    }

    // =========================================================
    // AST NODES
    // =========================================================

    private interface AstNode {
        Value eval(List<String> steps);
    }

    private record NumberNode(String raw) implements AstNode {
        @Override
        public Value eval(List<String> steps) {
            if (!raw.contains(".")) {
                return Value.ofInteger(new BigInteger(raw));
            }
            return Value.ofDecimal(new BigDecimal(raw));
        }
    }

    private record ConstantNode(String name, BigDecimal val) implements AstNode {
        @Override
        public Value eval(List<String> steps) {
            return Value.ofDecimal(val);
        }
    }

    private record UnaryNegateNode(AstNode inner) implements AstNode {
        @Override
        public Value eval(List<String> steps) {
            Value v = inner.eval(steps);
            Value res = v.isExactInteger()
                    ? Value.ofInteger(v.asExactInteger("negate").negate())
                    : Value.ofDecimal(v.asDecimal().negate());
            steps.add("-" + v.exactString() + " = " + res.exactString());
            return res;
        }
    }

    private record PercentPostfixNode(AstNode inner) implements AstNode {
        @Override
        public Value eval(List<String> steps) {
            Value v = inner.eval(steps);
            BigDecimal pct = v.asDecimal().divide(BigDecimal.valueOf(100), DEFAULT_MATH_CONTEXT);
            Value res = Value.ofDecimal(pct);
            steps.add(v.exactString() + "% = " + res.decimalString());
            return res;
        }
    }

    private record BinaryNode(TokenType op, String symbol, AstNode left, AstNode right) implements AstNode {
        @Override
        public Value eval(List<String> steps) {
            Value l = left.eval(steps);
            Value r = right.eval(steps);
            Value res = switch (op) {
                case PLUS -> l.isExactInteger() && r.isExactInteger()
                        ? Value.ofInteger(l.asExactInteger("+").add(r.asExactInteger("+")))
                        : Value.ofDecimal(l.asDecimal().add(r.asDecimal(), DEFAULT_MATH_CONTEXT));
                case MINUS -> l.isExactInteger() && r.isExactInteger()
                        ? Value.ofInteger(l.asExactInteger("-").subtract(r.asExactInteger("-")))
                        : Value.ofDecimal(l.asDecimal().subtract(r.asDecimal(), DEFAULT_MATH_CONTEXT));
                case STAR -> l.isExactInteger() && r.isExactInteger()
                        ? Value.ofInteger(l.asExactInteger("*").multiply(r.asExactInteger("*")))
                        : Value.ofDecimal(l.asDecimal().multiply(r.asDecimal(), DEFAULT_MATH_CONTEXT));
                case SLASH -> evalDivide(l, r);
                case PERCENT -> evalModulo(l, r);
                case CARET -> evalPower(l, r);
                default -> throw new IllegalArgumentException("Unsupported operator: " + symbol);
            };
            steps.add(l.exactString() + " " + symbol + " " + r.exactString() + " = " + res.exactString());
            return res;
        }

        private Value evalDivide(Value l, Value r) {
            if (r.asDecimal().compareTo(BigDecimal.ZERO) == 0) {
                throw new ArithmeticException("Division by zero is not allowed.");
            }
            if (l.isExactInteger() && r.isExactInteger()) {
                BigInteger li = l.asExactInteger("/");
                BigInteger ri = r.asExactInteger("/");
                BigInteger[] qr = li.divideAndRemainder(ri);
                if (qr[1].signum() == 0) {
                    return Value.ofInteger(qr[0]);
                }
            }
            return Value.ofDecimal(l.asDecimal().divide(r.asDecimal(), DEFAULT_MATH_CONTEXT));
        }

        private Value evalModulo(Value l, Value r) {
            if (r.asDecimal().compareTo(BigDecimal.ZERO) == 0) {
                throw new ArithmeticException("Modulo by zero is not allowed.");
            }
            if (l.isExactInteger() && r.isExactInteger()) {
                return Value.ofInteger(l.asExactInteger("%").remainder(r.asExactInteger("%")));
            }
            return Value.ofDecimal(l.asDecimal().remainder(r.asDecimal(), DEFAULT_MATH_CONTEXT));
        }
    }

    private static Value evalPower(Value base, Value exponent) {
        int exp = exponent.asBoundedInt("pow", -MAX_EXPONENT, MAX_EXPONENT);
        if (exp == 0) {
            return Value.ofInteger(BigInteger.ONE);
        }
        if (base.isExactInteger() && exp > 0) {
            BigInteger bi = base.asExactInteger("pow");
            if (bi.abs().toString().length() * (long) exp > 4000) {
                throw new ResourceLimitException("Power result exceeds maximum allowed digit budget.");
            }
            return Value.ofInteger(bi.pow(exp));
        }
        BigDecimal bd = base.asDecimal();
        if (exp < 0) {
            if (bd.compareTo(BigDecimal.ZERO) == 0) {
                throw new ArithmeticException("Zero cannot be raised to a negative power.");
            }
            BigDecimal positivePow = bd.pow(-exp, DEFAULT_MATH_CONTEXT);
            return Value.ofDecimal(BigDecimal.ONE.divide(positivePow, DEFAULT_MATH_CONTEXT));
        }
        return Value.ofDecimal(bd.pow(exp, DEFAULT_MATH_CONTEXT));
    }

    // =========================================================
    // FUNCTIONS (REUSING MATHUTILS)
    // =========================================================

    private record FunctionNode(String name, List<AstNode> args) implements AstNode {
        @Override
        public Value eval(List<String> steps) {
            List<Value> vals = new ArrayList<>(args.size());
            for (AstNode arg : args) {
                vals.add(arg.eval(steps));
            }
            Value res = dispatchFunction(name, vals, steps);
            return res;
        }
    }

    private static Value dispatchFunction(String name, List<Value> vals, List<String> steps) {
        return switch (name) {
            case "factorial" -> {
                requireExactCount(name, vals, 1);
                int n = vals.get(0).asBoundedInt("factorial", 0, MAX_FACTORIAL_INPUT);
                BigInteger res = MathUtils.factorial(n);
                steps.add("factorial(" + n + ") = " + res);
                yield Value.ofInteger(res);
            }
            case "fibonacci", "fib" -> {
                requireExactCount(name, vals, 1);
                int n = vals.get(0).asBoundedInt("fibonacci", 0, MAX_FIBONACCI_INPUT);
                BigInteger res = MathUtils.fibonacci(n);
                steps.add("fibonacci(" + n + ") = " + res);
                yield Value.ofInteger(res);
            }
            case "isprime", "is_prime", "prime" -> {
                requireExactCount(name, vals, 1);
                int n = vals.get(0).asBoundedInt("isPrime", Integer.MIN_VALUE, Integer.MAX_VALUE);
                boolean p = MathUtils.isPrime(n);
                steps.add("isPrime(" + n + ") = " + p);
                yield Value.ofInteger(p ? BigInteger.ONE : BigInteger.ZERO);
            }
            case "gcd" -> {
                requireMinCount(name, vals, 2);
                long g = MathUtils.gcd(
                        vals.get(0).asBoundedInt("gcd", Integer.MIN_VALUE, Integer.MAX_VALUE),
                        vals.get(1).asBoundedInt("gcd", Integer.MIN_VALUE, Integer.MAX_VALUE)
                );
                for (int i = 2; i < vals.size(); i++) {
                    int next = vals.get(i).asBoundedInt("gcd", Integer.MIN_VALUE, Integer.MAX_VALUE);
                    g = gcdLong(g, Math.abs((long) next));
                }
                BigInteger res = BigInteger.valueOf(g);
                steps.add("gcd(" + joinValues(vals) + ") = " + res);
                yield Value.ofInteger(res);
            }
            case "lcm" -> {
                requireMinCount(name, vals, 2);
                BigInteger lcm = BigInteger.valueOf(
                        vals.get(0).asBoundedInt("lcm", Integer.MIN_VALUE, Integer.MAX_VALUE)
                ).abs();
                for (int i = 1; i < vals.size(); i++) {
                    BigInteger next = BigInteger.valueOf(
                            vals.get(i).asBoundedInt("lcm", Integer.MIN_VALUE, Integer.MAX_VALUE)
                    ).abs();
                    if (lcm.signum() == 0 || next.signum() == 0) {
                        lcm = BigInteger.ZERO;
                    } else {
                        BigInteger g = lcm.gcd(next);
                        lcm = lcm.divide(g).multiply(next);
                    }
                }
                steps.add("lcm(" + joinValues(vals) + ") = " + lcm);
                yield Value.ofInteger(lcm);
            }
            case "sqrt" -> {
                requireExactCount(name, vals, 1);
                BigDecimal x = vals.get(0).asDecimal();
                if (x.signum() < 0) {
                    throw new ArithmeticException("Square root of a negative number is not supported in real arithmetic.");
                }
                BigDecimal s = x.sqrt(DEFAULT_MATH_CONTEXT);
                Value res = Value.ofDecimal(s);
                steps.add("sqrt(" + vals.get(0).exactString() + ") = " + res.decimalString());
                yield res;
            }
            case "abs" -> {
                requireExactCount(name, vals, 1);
                Value v = vals.get(0);
                Value res = v.isExactInteger()
                        ? Value.ofInteger(v.asExactInteger("abs").abs())
                        : Value.ofDecimal(v.asDecimal().abs());
                steps.add("abs(" + v.exactString() + ") = " + res.exactString());
                yield res;
            }
            case "pow" -> {
                requireExactCount(name, vals, 2);
                Value res = evalPower(vals.get(0), vals.get(1));
                steps.add("pow(" + vals.get(0).exactString() + ", " + vals.get(1).exactString() + ") = " + res.exactString());
                yield res;
            }
            case "round" -> {
                requireRangeCount(name, vals, 1, 2);
                int scale = vals.size() == 2 ? vals.get(1).asBoundedInt("round", 0, 20) : 0;
                BigDecimal rounded = vals.get(0).asDecimal().setScale(scale, RoundingMode.HALF_UP);
                Value res = scale == 0 ? Value.ofInteger(rounded.toBigIntegerExact()) : Value.ofDecimal(rounded);
                steps.add("round(" + joinValues(vals) + ") = " + res.exactString());
                yield res;
            }
            case "floor" -> {
                requireExactCount(name, vals, 1);
                BigInteger res = vals.get(0).asDecimal().setScale(0, RoundingMode.FLOOR).toBigIntegerExact();
                steps.add("floor(" + vals.get(0).exactString() + ") = " + res);
                yield Value.ofInteger(res);
            }
            case "ceil" -> {
                requireExactCount(name, vals, 1);
                BigInteger res = vals.get(0).asDecimal().setScale(0, RoundingMode.CEILING).toBigIntegerExact();
                steps.add("ceil(" + vals.get(0).exactString() + ") = " + res);
                yield Value.ofInteger(res);
            }
            case "min" -> {
                requireMinCount(name, vals, 1);
                Value best = vals.get(0);
                for (int i = 1; i < vals.size(); i++) {
                    if (vals.get(i).asDecimal().compareTo(best.asDecimal()) < 0) {
                        best = vals.get(i);
                    }
                }
                steps.add("min(" + joinValues(vals) + ") = " + best.exactString());
                yield best;
            }
            case "max" -> {
                requireMinCount(name, vals, 1);
                Value best = vals.get(0);
                for (int i = 1; i < vals.size(); i++) {
                    if (vals.get(i).asDecimal().compareTo(best.asDecimal()) > 0) {
                        best = vals.get(i);
                    }
                }
                steps.add("max(" + joinValues(vals) + ") = " + best.exactString());
                yield best;
            }
            case "sum" -> {
                requireMinCount(name, vals, 1);
                BigDecimal sum = BigDecimal.ZERO;
                boolean allInt = true;
                for (Value v : vals) {
                    if (!v.isExactInteger()) allInt = false;
                    sum = sum.add(v.asDecimal(), DEFAULT_MATH_CONTEXT);
                }
                Value res = allInt ? Value.ofInteger(sum.toBigIntegerExact()) : Value.ofDecimal(sum);
                steps.add("sum(" + joinValues(vals) + ") = " + res.exactString());
                yield res;
            }
            case "mean", "avg", "average" -> {
                requireMinCount(name, vals, 1);
                BigDecimal mean = computeMean(vals);
                Value res = Value.ofDecimal(mean);
                steps.add("mean(" + joinValues(vals) + ") = " + res.decimalString());
                yield res;
            }
            case "median" -> {
                requireMinCount(name, vals, 1);
                List<BigDecimal> sorted = new ArrayList<>(vals.size());
                for (Value v : vals) sorted.add(v.asDecimal());
                Collections.sort(sorted);
                int n = sorted.size();
                BigDecimal med = (n % 2 == 1)
                        ? sorted.get(n / 2)
                        : sorted.get(n / 2 - 1).add(sorted.get(n / 2), DEFAULT_MATH_CONTEXT)
                                .divide(BigDecimal.valueOf(2), DEFAULT_MATH_CONTEXT);
                Value res = Value.ofDecimal(med);
                steps.add("median(" + joinValues(vals) + ") = " + res.decimalString());
                yield res;
            }
            case "mode" -> {
                requireMinCount(name, vals, 1);
                Map<BigDecimal, Integer> freq = new HashMap<>();
                int maxCount = 0;
                BigDecimal modeVal = vals.get(0).asDecimal();
                for (Value v : vals) {
                    BigDecimal d = v.asDecimal().stripTrailingZeros();
                    int c = freq.getOrDefault(d, 0) + 1;
                    freq.put(d, c);
                    if (c > maxCount) {
                        maxCount = c;
                        modeVal = d;
                    }
                }
                Value res = Value.ofDecimal(modeVal);
                steps.add("mode(" + joinValues(vals) + ") = " + res.decimalString() + " (frequency " + maxCount + ")");
                yield res;
            }
            case "variance" -> {
                requireMinCount(name, vals, 1);
                BigDecimal var = computeVariance(vals);
                Value res = Value.ofDecimal(var);
                steps.add("variance(" + joinValues(vals) + ") = " + res.decimalString());
                yield res;
            }
            case "stddev", "std" -> {
                requireMinCount(name, vals, 1);
                BigDecimal var = computeVariance(vals);
                BigDecimal sd = var.sqrt(DEFAULT_MATH_CONTEXT);
                Value res = Value.ofDecimal(sd);
                steps.add("stddev(" + joinValues(vals) + ") = sqrt(" + var.stripTrailingZeros().toPlainString() + ") = " + res.decimalString());
                yield res;
            }
            case "pct", "percent" -> {
                requireExactCount(name, vals, 2);
                BigDecimal whole = vals.get(1).asDecimal();
                if (whole.compareTo(BigDecimal.ZERO) == 0) {
                    throw new ArithmeticException("Percentage denominator cannot be zero.");
                }
                BigDecimal pct = vals.get(0).asDecimal()
                        .divide(whole, DEFAULT_MATH_CONTEXT)
                        .multiply(BigDecimal.valueOf(100), DEFAULT_MATH_CONTEXT);
                Value res = Value.ofDecimal(pct);
                steps.add("pct(" + joinValues(vals) + ") = " + res.decimalString() + "%");
                yield res;
            }
            case "ratio" -> {
                requireExactCount(name, vals, 2);
                int a = vals.get(0).asBoundedInt("ratio", Integer.MIN_VALUE, Integer.MAX_VALUE);
                int b = vals.get(1).asBoundedInt("ratio", Integer.MIN_VALUE, Integer.MAX_VALUE);
                if (b == 0) {
                    throw new ArithmeticException("Ratio denominator cannot be zero.");
                }
                long g = MathUtils.gcd(a, b);
                long sa = a / g;
                long sb = b / g;
                steps.add("ratio(" + a + ", " + b + ") = " + sa + ":" + sb + " (gcd=" + g + ")");
                yield Value.ofDecimal(BigDecimal.valueOf(a).divide(BigDecimal.valueOf(b), DEFAULT_MATH_CONTEXT));
            }
            case "compound" -> {
                requireRangeCount(name, vals, 3, 4);
                BigDecimal principal = vals.get(0).asDecimal();
                BigDecimal rate = vals.get(1).asDecimal();
                int years = vals.get(2).asBoundedInt("compound years", 0, 500);
                int periodsPerYear = vals.size() == 4 ? vals.get(3).asBoundedInt("compounding periods", 1, 365) : 1;
                BigDecimal rateDecimal = rate.compareTo(BigDecimal.ONE) > 0
                        ? rate.divide(BigDecimal.valueOf(100), DEFAULT_MATH_CONTEXT)
                        : rate;
                BigDecimal periodicRate = rateDecimal.divide(BigDecimal.valueOf(periodsPerYear), DEFAULT_MATH_CONTEXT);
                int totalPeriods = years * periodsPerYear;
                if (totalPeriods > MAX_EXPONENT) {
                    throw new ResourceLimitException("Total compounding periods exceed limit of " + MAX_EXPONENT + ".");
                }
                BigDecimal growth = BigDecimal.ONE.add(periodicRate, DEFAULT_MATH_CONTEXT).pow(totalPeriods, DEFAULT_MATH_CONTEXT);
                BigDecimal amount = principal.multiply(growth, DEFAULT_MATH_CONTEXT);
                Value res = Value.ofDecimal(amount);
                steps.add(
                        "compound(P=" + principal.stripTrailingZeros().toPlainString()
                                + ", r=" + rateDecimal.stripTrailingZeros().toPlainString()
                                + ", n=" + periodsPerYear
                                + ", t=" + years + ") = " + res.decimalString()
                );
                yield res;
            }
            default -> throw new IllegalArgumentException("Unsupported mathematical function: '" + name + "'");
        };
    }

    private static long gcdLong(long x, long y) {
        while (y != 0) {
            long r = x % y;
            x = y;
            y = r;
        }
        return x;
    }

    private static BigDecimal computeMean(List<Value> vals) {
        BigDecimal sum = BigDecimal.ZERO;
        for (Value v : vals) {
            sum = sum.add(v.asDecimal(), DEFAULT_MATH_CONTEXT);
        }
        return sum.divide(BigDecimal.valueOf(vals.size()), DEFAULT_MATH_CONTEXT);
    }

    private static BigDecimal computeVariance(List<Value> vals) {
        BigDecimal mean = computeMean(vals);
        BigDecimal sqSum = BigDecimal.ZERO;
        for (Value v : vals) {
            BigDecimal diff = v.asDecimal().subtract(mean, DEFAULT_MATH_CONTEXT);
            sqSum = sqSum.add(diff.multiply(diff, DEFAULT_MATH_CONTEXT), DEFAULT_MATH_CONTEXT);
        }
        return sqSum.divide(BigDecimal.valueOf(vals.size()), DEFAULT_MATH_CONTEXT);
    }

    private static void requireExactCount(String name, List<Value> vals, int count) {
        if (vals.size() != count) {
            throw new IllegalArgumentException(
                    "Function '" + name + "' requires exactly " + count + " argument(s), got " + vals.size()
            );
        }
    }

    private static void requireMinCount(String name, List<Value> vals, int min) {
        if (vals.size() < min) {
            throw new IllegalArgumentException(
                    "Function '" + name + "' requires at least " + min + " argument(s), got " + vals.size()
            );
        }
    }

    private static void requireRangeCount(String name, List<Value> vals, int min, int max) {
        if (vals.size() < min || vals.size() > max) {
            throw new IllegalArgumentException(
                    "Function '" + name + "' requires between " + min + " and " + max + " arguments, got " + vals.size()
            );
        }
    }

    private static String joinValues(List<Value> vals) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < vals.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(vals.get(i).exactString());
        }
        return sb.toString();
    }

    private static final class ResourceLimitException extends RuntimeException {
        ResourceLimitException(String message) {
            super(message);
        }
    }
}
