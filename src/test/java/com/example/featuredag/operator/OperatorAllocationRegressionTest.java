package com.example.featuredag.operator;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.operator.builtin.AddOperator;
import com.example.featuredag.operator.builtin.ConcatOperator;
import com.example.featuredag.operator.builtin.MaxOperator;
import com.example.featuredag.operator.builtin.MinOperator;
import com.example.featuredag.operator.builtin.ToIntOperator;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class OperatorAllocationRegressionTest {
    @Test public void twoIntegralOperandsKeepLeftCarrierOnTies() {
        Object left = Integer.valueOf(4096);
        Object right = Long.valueOf(4096);
        assertSame(left, new MinOperator().evaluate(Jdk8Compat.<Object>listOf(left, right)));
        assertSame(right, new MaxOperator().evaluate(Jdk8Compat.<Object>listOf(right, left)));
        assertEquals(Long.MIN_VALUE, new MinOperator().evaluate(Jdk8Compat.<Object>listOf(Long.MAX_VALUE, Long.MIN_VALUE)));
        assertEquals(Long.MAX_VALUE, new MaxOperator().evaluate(Jdk8Compat.<Object>listOf(Long.MAX_VALUE, Long.MIN_VALUE)));
    }

    @Test public void sequenceResultsAreReadOnlyAndIndependentOfInputsAndLaterCalls() {
        AddOperator add = new AddOperator();
        List<Integer> source = new ArrayList<Integer>(Jdk8Compat.listOf(1, 2, 3));
        List<?> result = (List<?>) add.evaluate(Jdk8Compat.<Object>listOf(source, 10));
        source.set(0, 100);
        assertEquals(Jdk8Compat.listOf(101L, 3L, 4L), add.evaluate(Jdk8Compat.<Object>listOf(source, 1)));
        assertEquals(Jdk8Compat.listOf(11L, 12L, 13L), result);
        assertThrows(UnsupportedOperationException.class, () -> result.remove(0));
    }

    @Test public void castBoundariesAndFallbackKeepExistingSemantics() {
        ToIntOperator cast = new ToIntOperator();
        assertEquals(Arrays.asList(Integer.MIN_VALUE, Integer.MAX_VALUE, -1),
                cast.evaluate(Jdk8Compat.<Object>listOf(
                        Jdk8Compat.<Object>listOf((long) Integer.MIN_VALUE, (long) Integer.MAX_VALUE, "-1.9"))));
        for (long value : new long[]{(long) Integer.MAX_VALUE + 1, (long) Integer.MIN_VALUE - 1}) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> cast.evaluate(Jdk8Compat.<Object>listOf(value)));
            assertEquals("to_int overflow for value: " + value, ex.getMessage());
        }
    }

    @Test public void readOnlyScalarKernelsOptInToBorrowing() {
        assertTrue(new MinOperator() instanceof BorrowedArgumentsKernel);
        assertTrue(new MaxOperator() instanceof BorrowedArgumentsKernel);
        assertTrue(new ConcatOperator() instanceof BorrowedArgumentsKernel);
        assertTrue(new ToIntOperator() instanceof BorrowedArgumentsKernel);
    }
}
