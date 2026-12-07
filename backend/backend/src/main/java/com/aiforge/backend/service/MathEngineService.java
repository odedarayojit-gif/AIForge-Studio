package com.aiforge.backend.service;

import com.aiforge.backend.util.MathEngine;
import com.aiforge.backend.util.MathEngine.MathEvaluationResult;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic mathematical intelligence service shared by Chat, Voice, and REST callers.
 */
@Service
public class MathEngineService {

    private static final Pattern PURE_EXPRESSION_RE = Pattern.compile(
            "^(?:(?:calculate|compute|evaluate|solve|what is|what's)\\s+)?([0-9a-zA-Z_.,+\\-*/%^()\\s]+?)\\??$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern MATH_OPERATOR_OR_FUNC_RE = Pattern.compile(
            "(?:[+\\-*/%^]|\\b(?:factorial|fibonacci|fib|isprime|is_prime|prime|gcd|lcm|sqrt|abs|pow|round|floor|ceil|min|max|sum|mean|avg|average|median|mode|variance|stddev|std|pct|percent|ratio|compound)\\s*\\()",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern COMPOUND_SCENARIO_RE = Pattern.compile(
            "(?:(?:compound(?:\\s+interest)?|investment|principal)\\b[^0-9]*)?(\\d+(?:\\.\\d+)?)\\s*(?:at|@)\\s*(\\d+(?:\\.\\d+)?)\\s*%[^0-9]+(\\d+)\\s*(?:years?|yrs?)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern NUMBER_LIST_RE = Pattern.compile("-?\\d+(?:\\.\\d+)?");

    private static final Pattern PERCENT_OF_RE = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*%\\s*of\\s*(\\d+(?:\\.\\d+)?)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern PRIME_QUESTION_RE = Pattern.compile(
            "(?:is\\s+(-?\\d+)\\s+(?:a\\s+)?prime|check\\s+if\\s+(-?\\d+)\\s+is\\s+prime)",
            Pattern.CASE_INSENSITIVE
    );

    public MathEvaluationResult evaluateExpression(String expression) {
        return MathEngine.evaluate(expression);
    }

    /**
     * Attempt deterministic evaluation of a natural-language math/statistics/financial query.
     * Returns empty for ordinary non-math conversation or code/project questions.
     */
    public Optional<MathEvaluationResult> tryEvaluateNaturalLanguage(String query) {
        if (query == null || query.isBlank()) {
            return Optional.empty();
        }
        String trimmed = query.trim();
        if (trimmed.length() > MathEngine.MAX_EXPRESSION_LENGTH) {
            return Optional.empty();
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);

        // 1. Compare two compound-interest investment growth scenarios
        if ((lower.contains("compare") || lower.contains(" vs ") || lower.contains("versus"))
                && (lower.contains("compound") || lower.contains("investment") || lower.contains("growth"))) {
            List<Scenario> scenarios = extractScenarios(trimmed);
            if (scenarios.size() >= 2) {
                Scenario s1 = scenarios.get(0);
                Scenario s2 = scenarios.get(1);
                MathEvaluationResult r1 = MathEngine.evaluate(
                        "compound(" + s1.principal + ", " + s1.rate + ", " + s1.years + ")"
                );
                MathEvaluationResult r2 = MathEngine.evaluate(
                        "compound(" + s2.principal + ", " + s2.rate + ", " + s2.years + ")"
                );
                if (r1.success() && r2.success()) {
                    BigDecimal d1 = new BigDecimal(r1.decimalResult());
                    BigDecimal d2 = new BigDecimal(r2.decimalResult());
                    BigDecimal diff = d2.subtract(d1, MathEngine.DEFAULT_MATH_CONTEXT).abs().stripTrailingZeros();
                    List<String> steps = new ArrayList<>();
                    steps.addAll(r1.steps());
                    steps.addAll(r2.steps());
                    steps.add("Difference = |" + d2.toPlainString() + " - " + d1.toPlainString() + "| = " + diff.toPlainString());
                    return Optional.of(new MathEvaluationResult(
                            true,
                            "computed",
                            "Scenario 1: compound(" + s1.principal + ", " + s1.rate + "%, " + s1.years + "y) vs Scenario 2: compound(" + s2.principal + ", " + s2.rate + "%, " + s2.years + "y)",
                            null,
                            "Scenario 1 = " + r1.decimalResult() + ", Scenario 2 = " + r2.decimalResult() + ", Difference = " + diff.toPlainString(),
                            MathEngine.DEFAULT_MATH_CONTEXT.getPrecision(),
                            List.copyOf(steps),
                            null
                    ));
                }
            }
        }

        // 2. Single compound interest scenario
        if (lower.contains("compound") || lower.contains("investment growth")) {
            List<Scenario> scenarios = extractScenarios(trimmed);
            if (scenarios.size() == 1) {
                Scenario s = scenarios.get(0);
                return Optional.of(MathEngine.evaluate(
                        "compound(" + s.principal + ", " + s.rate + ", " + s.years + ")"
                ));
            }
        }

        // 3. Prime check question ("Is 17 prime?")
        Matcher primeMatcher = PRIME_QUESTION_RE.matcher(trimmed);
        if (primeMatcher.find()) {
            String num = primeMatcher.group(1) != null ? primeMatcher.group(1) : primeMatcher.group(2);
            MathEvaluationResult res = MathEngine.evaluate("isPrime(" + num + ")");
            boolean prime = "1".equals(res.exactResult());
            return Optional.of(new MathEvaluationResult(
                    res.success(),
                    res.status(),
                    res.normalizedExpression(),
                    prime ? "true (prime)" : "false (not prime)",
                    res.decimalResult(),
                    res.precision(),
                    res.steps(),
                    res.error()
            ));
        }

        // 4. "X% of Y"
        Matcher pctOf = PERCENT_OF_RE.matcher(trimmed);
        if (pctOf.find() && lower.length() < 80) {
            return Optional.of(MathEngine.evaluate("(" + pctOf.group(1) + "%) * " + pctOf.group(2)));
        }

        // 5. Natural-language GCD & LCM / Statistics datasets
        if (lower.contains("gcd") || lower.contains("lcm")) {
            List<String> nums = extractNumbers(trimmed);
            if (nums.size() >= 2) {
                String argList = String.join(", ", nums);
                if (lower.contains("gcd") && lower.contains("lcm")) {
                    MathEvaluationResult g = MathEngine.evaluate("gcd(" + argList + ")");
                    MathEvaluationResult l = MathEngine.evaluate("lcm(" + argList + ")");
                    if (!g.success()) return Optional.of(g);
                    if (!l.success()) return Optional.of(l);
                    List<String> steps = new ArrayList<>();
                    steps.addAll(g.steps());
                    steps.addAll(l.steps());
                    return Optional.of(new MathEvaluationResult(
                            true,
                            "computed",
                            "gcd(" + argList + "), lcm(" + argList + ")",
                            "GCD = " + g.exactResult() + ", LCM = " + l.exactResult(),
                            "GCD = " + g.exactResult() + ", LCM = " + l.exactResult(),
                            MathEngine.DEFAULT_MATH_CONTEXT.getPrecision(),
                            List.copyOf(steps),
                            null
                    ));
                }
                String fn = lower.contains("gcd") ? "gcd" : "lcm";
                return Optional.of(MathEngine.evaluate(fn + "(" + argList + ")"));
            }
        }

        if (lower.contains("mean") || lower.contains("median") || lower.contains("mode")
                || lower.contains("variance") || lower.contains("standard deviation") || lower.contains("stddev")) {
            List<String> nums = extractNumbers(trimmed);
            if (nums.size() >= 2) {
                String argList = String.join(", ", nums);
                List<String> requested = new ArrayList<>();
                if (lower.contains("mean") || lower.contains("average")) requested.add("mean");
                if (lower.contains("median")) requested.add("median");
                if (lower.contains("mode")) requested.add("mode");
                if (lower.contains("variance")) requested.add("variance");
                if (lower.contains("standard deviation") || lower.contains("stddev")) requested.add("stddev");

                if (requested.size() == 1) {
                    return Optional.of(MathEngine.evaluate(requested.get(0) + "(" + argList + ")"));
                }
                List<String> steps = new ArrayList<>();
                List<String> summaryParts = new ArrayList<>();
                for (String fn : requested) {
                    MathEvaluationResult r = MathEngine.evaluate(fn + "(" + argList + ")");
                    if (!r.success()) return Optional.of(r);
                    steps.addAll(r.steps());
                    summaryParts.add(fn + " = " + r.decimalResult());
                }
                return Optional.of(new MathEvaluationResult(
                        true,
                        "computed",
                        String.join(", ", requested) + " of [" + argList + "]",
                        null,
                        String.join(", ", summaryParts),
                        MathEngine.DEFAULT_MATH_CONTEXT.getPrecision(),
                        List.copyOf(steps),
                        null
                ));
            }
        }

        // 6. Direct expression / function evaluation
        Matcher exprMatcher = PURE_EXPRESSION_RE.matcher(trimmed);
        if (exprMatcher.matches()) {
            String candidate = exprMatcher.group(1).trim();
            if (MATH_OPERATOR_OR_FUNC_RE.matcher(candidate).find()
                    && NUMBER_LIST_RE.matcher(candidate).find()) {
                return Optional.of(MathEngine.evaluate(candidate));
            }
        }

        return Optional.empty();
    }

    private record Scenario(String principal, String rate, String years) {
    }

    private static List<Scenario> extractScenarios(String text) {
        List<Scenario> list = new ArrayList<>();
        Matcher m = COMPOUND_SCENARIO_RE.matcher(text);
        while (m.find()) {
            list.add(new Scenario(m.group(1), m.group(2), m.group(3)));
        }
        return list;
    }

    private static List<String> extractNumbers(String text) {
        List<String> nums = new ArrayList<>();
        Matcher m = NUMBER_LIST_RE.matcher(text);
        while (m.find() && nums.size() < MathEngine.MAX_VARIADIC_ARGS) {
            nums.add(m.group());
        }
        return nums;
    }
}
