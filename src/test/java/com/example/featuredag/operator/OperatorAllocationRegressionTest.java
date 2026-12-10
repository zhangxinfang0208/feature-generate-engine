package com.example.featuredag.operator;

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
        assertSame(left, new MinOperator().evaluate(List.of(left, right)));
        assertSame(right, new MaxOperator().evaluate(List.of(right, left)));
        assertEquals(Long.MIN_VALUE, new MinOperator().evaluate(List.of(Long.MAX_VALUE, Long.MIN_VALUE)));
        assertEquals(Long.MAX_VALUE, new MaxOperator().evaluate(List.of(Long.MAX_VALUE, Long.MIN_VALUE)));
    }

    @Test public void sequenceResultsAreReadOnlyAndIndependentOfInputsAndLaterCalls() {
        var add = new AddOperator();
        var source = new ArrayList<>(List.of(1, 2, 3));
        var result = (List<?>) add.evaluate(List.of(source, 10));
        source.set(0, 100);
        assertEquals(List.of(101L, 3L, 4L), add.evaluate(List.of(source, 1)));
        assertEquals(List.of(11L, 12L, 13L), result);
        assertThrows(UnsupportedOperationException.class, () -> result.remove(0));
    }

    @Test public void castBoundariesAndFallbackKeepExistingSemantics() {
        var cast = new ToIntOperator();
        assertEquals(Arrays.asList(Integer.MIN_VALUE, Integer.MAX_VALUE, -1),
                cast.evaluate(List.of(List.of((long) Integer.MIN_VALUE, (long) Integer.MAX_VALUE, "-1.9"))));
        for (long value : new long[]{(long) Integer.MAX_VALUE + 1, (long) Integer.MIN_VALUE - 1}) {
            var ex = assertThrows(IllegalArgumentException.class, () -> cast.evaluate(List.of(value)));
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
