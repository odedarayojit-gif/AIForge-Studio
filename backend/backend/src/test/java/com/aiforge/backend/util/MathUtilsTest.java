package com.aiforge.backend.util;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;

import static org.junit.jupiter.api.Assertions.*;

class MathUtilsTest {

    @Test
    void factorialOfZeroAndOneReturnsOne() {
        assertEquals(BigInteger.ONE, MathUtils.factorial(0));
        assertEquals(BigInteger.ONE, MathUtils.factorial(1));
    }

    @Test
    void factorialOfSmallAndMediumInputsReturnsExactValues() {
        assertEquals(BigInteger.valueOf(120L), MathUtils.factorial(5));
        assertEquals(BigInteger.valueOf(3_628_800L), MathUtils.factorial(10));
        assertEquals(new BigInteger("2432902008176640000"), MathUtils.factorial(20));
    }

    @Test
    void factorialOfLargeInputReturnsExactBigInteger() {
        BigInteger expected100 = new BigInteger(
                "93326215443944152681699238856266700490715968264381621468592963895217599993229915608941463976156518286253697920827223758251185210916864000000000000000000000000"
        );
        assertEquals(expected100, MathUtils.factorial(100));
    }

    @Test
    void factorialRejectsNegativeInputs() {
        assertThrows(IllegalArgumentException.class, () -> MathUtils.factorial(-1));
        assertThrows(IllegalArgumentException.class, () -> MathUtils.factorial(Integer.MIN_VALUE));
    }

    @Test
    void fibonacciBaseCasesAndSmallInputs() {
        assertEquals(BigInteger.ZERO, MathUtils.fibonacci(0));
        assertEquals(BigInteger.ONE, MathUtils.fibonacci(1));
        assertEquals(BigInteger.ONE, MathUtils.fibonacci(2));
        assertEquals(BigInteger.valueOf(5L), MathUtils.fibonacci(5));
        assertEquals(BigInteger.valueOf(55L), MathUtils.fibonacci(10));
        assertEquals(BigInteger.valueOf(6765L), MathUtils.fibonacci(20));
    }

    @Test
    void fibonacciOfLargeInputReturnsExactBigInteger() {
        assertEquals(new BigInteger("354224848179261915075"), MathUtils.fibonacci(100));
    }

    @Test
    void fibonacciRejectsNegativeInputs() {
        assertThrows(IllegalArgumentException.class, () -> MathUtils.fibonacci(-1));
        assertThrows(IllegalArgumentException.class, () -> MathUtils.fibonacci(Integer.MIN_VALUE));
    }

    @Test
    void isPrimeRejectsNonPositiveAndOne() {
        assertFalse(MathUtils.isPrime(Integer.MIN_VALUE));
        assertFalse(MathUtils.isPrime(-7));
        assertFalse(MathUtils.isPrime(-1));
        assertFalse(MathUtils.isPrime(0));
        assertFalse(MathUtils.isPrime(1));
    }

    @Test
    void isPrimeIdentifiesPrimesAndCompositesIncludingMaxInt() {
        assertTrue(MathUtils.isPrime(2));
        assertTrue(MathUtils.isPrime(3));
        assertTrue(MathUtils.isPrime(5));
        assertTrue(MathUtils.isPrime(17));
        assertTrue(MathUtils.isPrime(Integer.MAX_VALUE));

        assertFalse(MathUtils.isPrime(4));
        assertFalse(MathUtils.isPrime(9));
        assertFalse(MathUtils.isPrime(25));
        assertFalse(MathUtils.isPrime(Integer.MAX_VALUE - 1));
    }

    @Test
    void gcdHandlesStandardAndZeroInputs() {
        assertEquals(6L, MathUtils.gcd(12, 18));
        assertEquals(25L, MathUtils.gcd(100, 25));
        assertEquals(1L, MathUtils.gcd(17, 13));
        assertEquals(5L, MathUtils.gcd(0, 5));
        assertEquals(0L, MathUtils.gcd(0, 0));
    }

    @Test
    void gcdHandlesNegativeInputsAndExtremeValuesWithoutOverflow() {
        assertEquals(6L, MathUtils.gcd(-12, 18));
        assertEquals(6L, MathUtils.gcd(12, -18));
        assertEquals(6L, MathUtils.gcd(-12, -18));
        assertEquals(2147483648L, MathUtils.gcd(Integer.MIN_VALUE, 0));
        assertEquals(1L, MathUtils.gcd(Integer.MIN_VALUE, Integer.MAX_VALUE));
    }
}
