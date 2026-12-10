package com.example.featuredag.operator;

import com.example.featuredag.operator.builtin.ToBigintOperator;
import com.example.featuredag.operator.builtin.ToIntOperator;
import org.junit.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

public class FloatingCastKernelTest {
    private final ToIntOperator toInt = new ToIntOperator();
    private final ToBigintOperator toLong = new ToBigintOperator();

    private void check(Number n) {
        if (!Double.isFinite(n.doubleValue())) {
            assertThrows(IllegalArgumentException.class, () -> toInt.evaluate(List.of(n)));
            assertThrows(IllegalArgumentException.class, () -> toLong.evaluate(List.of(n)));
            return;
        }
        BigDecimal truncated = new BigDecimal(n.toString()).setScale(0, RoundingMode.DOWN);
        if (truncated.compareTo(BigDecimal.valueOf(Long.MIN_VALUE)) >= 0
                && truncated.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) <= 0) {
            assertEquals(truncated.longValueExact(), toLong.evaluate(List.of(n)));
        } else {
            assertThrows(IllegalArgumentException.class, () -> toLong.evaluate(List.of(n)));
        }
        if (truncated.compareTo(BigDecimal.valueOf(Integer.MIN_VALUE)) >= 0
                && truncated.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) <= 0) {
            assertEquals(truncated.intValueExact(), toInt.evaluate(List.of(n)));
        } else {
            assertThrows(IllegalArgumentException.class, () -> toInt.evaluate(List.of(n)));
        }
    }

    @Test public void binaryFastPathMatchesPriorDecimalContract() {
        for (double n : new double[]{-0.0, -1.9, 1.795884584E9, 0x1.0p53, 0x1.0p63,
                0x1.0p31, Double.NaN, Double.POSITIVE_INFINITY, Double.MIN_VALUE}) {
            for (double edge : new double[]{n, -n, Math.nextDown(n), Math.nextUp(n)}) check(edge);
        }
        for (float n : new float[]{0x1.0p24f, 1.795884584E9f, Float.MAX_VALUE, Float.NaN}) {
            for (float edge : new float[]{n, -n, Math.nextDown(n), Math.nextUp(n)}) check(edge);
        }
        Random random = new Random(24);
        for (int i = 0; i < 2000; i++) {
            check(Double.longBitsToDouble(random.nextLong()));
            check(Float.intBitsToFloat(random.nextInt()));
        }
    }

    @Test public void nativeAndLegacyAdapterAgreeOnMixedRowsAndFailures() {
        var input = new ListBatchColumn(List.of(List.of(1.5, -2.7), "bad",
                List.of(1.0, Double.NaN), List.of(), 4.5f, 0x1.0p63));
        var call = new BatchOperatorCall(new BatchLayout() {
            public BatchDomain domain() { return BatchDomain.ONLINE_CANDIDATE; }
            public int rowCount() { return input.size(); }
            public int groupIndexAt(int row) { return 0; }
            public int indexInGroupAt(int row) { return row; }
        }, List.of(input));
        var registry = OperatorRegistry.standard();
        for (String op : List.of("to_int", "to_bigint")) {
            var nativeResult = registry.evaluateBatchRecovering(op, call, BatchKernelKind.NATIVE);
            var adapted = registry.evaluateBatchRecovering(op, call, BatchKernelKind.SCALAR_ADAPTER);
            assertEquals(adapted.rowFailures().keySet(), nativeResult.rowFailures().keySet());
            for (int row = 0; row < input.size(); row++) {
                assertEquals(adapted.values().valueAt(row), nativeResult.values().valueAt(row));
                if (adapted.rowFailures().containsKey(row)) {
                    assertEquals(adapted.rowFailures().get(row).getMessage(), nativeResult.rowFailures().get(row).getMessage());
                }
            }
        }
    }
}
