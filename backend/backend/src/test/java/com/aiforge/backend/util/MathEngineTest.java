package com.aiforge.backend.util;

import com.aiforge.backend.service.MathEngineService;
import com.aiforge.backend.util.MathEngine.MathEvaluationResult;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class MathEngineTest {

    private final MathEngineService service = new MathEngineService();

    @Test
    void evaluatesPrecedenceAndNestedParentheses() {
        MathEvaluationResult res = MathEngine.evaluate("2 + 3 * (4 + 5)^2 - 10 / 2");
        assertTrue(res.success());
        assertEquals("240", res.exactResult());
        assertEquals("240", res.decimalResult());
        assertFalse(res.steps().isEmpty());
    }

    @Test
    void evaluatesRightAssociativeExponentiationAndUnaryMinus() {
        MathEvaluationResult res = MathEngine.evaluate("2^3^2 + -5");
        assertTrue(res.success());
        // 2^(3^2) = 512, 512 + (-5) = 507
        assertEquals("507", res.exactResult());
    }

    @Test
    void evaluatesBigIntegerFactorialAndFibonacciWithoutOverflow() {
        MathEvaluationResult fact = MathEngine.evaluate("factorial(25)");
        assertTrue(fact.success());
        assertEquals("15511210043330985984000000", fact.exactResult());

        MathEvaluationResult fib = MathEngine.evaluate("fibonacci(100)");
        assertTrue(fib.success());
        assertEquals("354224848179261915075", fib.exactResult());
    }

    @Test
    void evaluatesNumberTheoryFunctionsConsistentlyWithMathUtils() {
        MathEvaluationResult primeTrue = MathEngine.evaluate("isPrime(2147483647)");
        assertTrue(primeTrue.success());
        assertEquals("1", primeTrue.exactResult());

        MathEvaluationResult primeFalse = MathEngine.evaluate("isPrime(2147483646)");
        assertTrue(primeFalse.success());
        assertEquals("0", primeFalse.exactResult());

        MathEvaluationResult gcdRes = MathEngine.evaluate("gcd(24, 36, 42)");
        assertTrue(gcdRes.success());
        assertEquals("6", gcdRes.exactResult());

        MathEvaluationResult lcmRes = MathEngine.evaluate("lcm(12, 15, 20)");
        assertTrue(lcmRes.success());
        assertEquals("60", lcmRes.exactResult());
    }

    @Test
    void evaluatesHighPrecisionDecimalsAndPercentage() {
        MathEvaluationResult pct = MathEngine.evaluate("18% * 250");
        assertTrue(pct.success());
        assertEquals("45", pct.decimalResult());

        MathEvaluationResult sqrt = MathEngine.evaluate("sqrt(2)");
        assertTrue(sqrt.success());
        assertTrue(sqrt.decimalResult().startsWith("1.414213562373095"));
    }

    @Test
    void evaluatesStatisticsFunctionsAndHandlesEmptyOrInvalidInputs() {
        assertEquals("30", MathEngine.evaluate("mean(10, 20, 30, 40, 50)").decimalResult());
        assertEquals("25", MathEngine.evaluate("median(10, 20, 30, 40)").decimalResult());
        assertEquals("20", MathEngine.evaluate("mode(10, 20, 20, 30)").decimalResult());
        assertEquals("0", MathEngine.evaluate("variance(5, 5, 5)").decimalResult());
        assertEquals("0", MathEngine.evaluate("stddev(5, 5, 5)").decimalResult());

        assertFalse(MathEngine.evaluate("mean()").success());
        assertFalse(MathEngine.evaluate("10 / 0").success());
        assertFalse(MathEngine.evaluate("sqrt(-9)").success());
        assertFalse(MathEngine.evaluate("factorial(-1)").success());
    }

    @Test
    void enforcesResourceExhaustionBounds() {
        String tooLong = "1+".repeat(300) + "1";
        assertFalse(MathEngine.evaluate(tooLong).success());
        assertFalse(MathEngine.evaluate("factorial(501)").success());
        assertFalse(MathEngine.evaluate("fibonacci(2001)").success());
        assertFalse(MathEngine.evaluate("2^1001").success());

        String deep = "(".repeat(40) + "1" + ")".repeat(40);
        assertFalse(MathEngine.evaluate(deep).success());
    }

    @Test
    void evaluatesNaturalLanguagePromptsAndCompoundInterestComparison() {
        Optional<MathEvaluationResult> prime = service.tryEvaluateNaturalLanguage("Is 2147483647 prime?");
        assertTrue(prime.isPresent());
        assertTrue(prime.get().success());
        assertEquals("true (prime)", prime.get().exactResult());

        Optional<MathEvaluationResult> pct = service.tryEvaluateNaturalLanguage("Calculate 15% of 240");
        assertTrue(pct.isPresent());
        assertTrue(pct.get().success());
        assertEquals("36", pct.get().decimalResult());

        Optional<MathEvaluationResult> gcdRes = service.tryEvaluateNaturalLanguage("Find the GCD of 48, 180, and 36");
        assertTrue(gcdRes.isPresent());
        assertTrue(gcdRes.get().success());
        assertEquals("12", gcdRes.get().exactResult());

        Optional<MathEvaluationResult> stats = service.tryEvaluateNaturalLanguage("Calculate the mean of 10, 20, 30, 40");
        assertTrue(stats.isPresent());
        assertTrue(stats.get().success());
        assertEquals("25", stats.get().decimalResult());

        Optional<MathEvaluationResult> cmp = service.tryEvaluateNaturalLanguage(
                "Compare compound interest on 10000 at 6% for 10 years vs 10000 at 8% for 7 years"
        );
        assertTrue(cmp.isPresent());
        assertTrue(cmp.get().success());
        assertTrue(cmp.get().toFormattedAnswer().contains("Scenario 1"));
        assertTrue(cmp.get().toFormattedAnswer().contains("Scenario 2"));
        assertTrue(cmp.get().toFormattedAnswer().contains("Difference"));

        // Non-math natural language should return empty
        assertTrue(service.tryEvaluateNaturalLanguage("Explain how Spring Boot works").isEmpty());
        assertTrue(service.tryEvaluateNaturalLanguage("Research official Spring Boot REST docs").isEmpty());
    }
}
