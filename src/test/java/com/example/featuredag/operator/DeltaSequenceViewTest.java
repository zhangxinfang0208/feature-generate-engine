package com.example.featuredag.operator;

import org.junit.Test;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class DeltaSequenceViewTest {
    private final OperatorRegistry registry = OperatorRegistry.standard();

    private static final class DualView extends AbstractList<Double> implements OperatorSequence {
        final double[] values;

        DualView(double... values) { this.values = values; }
        @Override public int size() { return values.length; }
        @Override public Double get(int index) { throw new AssertionError("must read logical view"); }
        @Override public Object elementAt(int index) { return values[index]; }
        @Override public OperatorSequence filterByColumn(String column, Object value) {
            throw new UnsupportedOperationException();
        }
    }

    @Test public void singleAndNativeUseLogicalOrderEvenForDualProtocol() {
        DualView input = new DualView(7, 1, 7);
        List<?> expected = Arrays.asList(3.0, 9.0, 3.0);
        assertEquals(expected, registry.evaluate("calc_delta_seq", Arrays.<Object>asList(input, 10)));
        BatchLayout layout = new BatchLayout() {
            @Override public BatchDomain domain() { return BatchDomain.ONLINE_CANDIDATE; }
            @Override public int rowCount() { return 4; }
            @Override public int groupIndexAt(int row) { return 0; }
            @Override public int indexInGroupAt(int row) { return row; }
        };
        BatchOperatorCall call = new BatchOperatorCall(layout, Arrays.<BatchColumn>asList(
                new ListBatchColumn(Arrays.asList(input, new DualView(8, Double.NaN), new DualView(), input)),
                new ListBatchColumn(Collections.nCopies(4, 10))));
        BatchOperatorResult result = registry.evaluateBatchRecovering("calc_delta_seq", call);
        assertEquals(expected, result.values().valueAt(0));
        assertEquals(Collections.singleton(1), result.rowFailures().keySet());
        assertTrue(result.rowFailures().get(1).getMessage().contains("index 1"));
        assertEquals(Collections.emptyList(), result.values().valueAt(2));
        assertSame(result.values().valueAt(0), result.values().valueAt(3));
    }

    @Test public void directViewReadErrorKeepsTheLocalIndexAndCause() {
        final IllegalStateException unreadable = new IllegalStateException("cannot read");
        OperatorSequence view = new OperatorSequence() {
            @Override public int size() { return 2; }
            @Override public Object elementAt(int index) {
                if (index == 1) throw unreadable;
                return 5;
            }
            @Override public OperatorSequence filterByColumn(String column, Object value) {
                throw new UnsupportedOperationException();
            }
        };
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> registry.evaluate("calc_delta_seq", Arrays.<Object>asList(view, 10)));
        assertTrue(error.getMessage().contains("index 1"));
        assertSame(unreadable, error.getCause());
    }
}
