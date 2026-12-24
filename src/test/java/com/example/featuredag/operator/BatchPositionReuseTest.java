package com.example.featuredag.operator;

import org.junit.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.RandomAccess;

import static org.junit.Assert.*;

public class BatchPositionReuseTest {
    private final OperatorRegistry registry = OperatorRegistry.standard();

    private static final class History extends AbstractList<Object> implements RandomAccess {
        final Object[] values;
        int reads;
        History(Object... values) { this.values = values; }
        @Override public int size() { return values.length; }
        @Override public Object get(int i) { reads++; return values[i]; }
    }

    private static final class UnreadableHistory extends AbstractList<Object> implements RandomAccess {
        @Override public int size() { return 3; }
        @Override public Object get(int i) {
            if (i == 1) throw new IllegalStateException("unreadable history");
            return 10;
        }
    }

    private List<?> select(List<?> history, Integer... positions) {
        return (List<?>) registry.evaluate("slice_by_indices",
                Arrays.<Object>asList(history, Arrays.asList(positions)));
    }

    private static BatchColumn column(Object... rows) {
        return new ListBatchColumn(Arrays.asList(rows));
    }

    private static BatchColumn repeat(Object value, int size) {
        return new ListBatchColumn(Collections.nCopies(size, value));
    }

    private BatchOperatorResult batch(String op, final int groupSize, BatchColumn... columns) {
        final int count = columns[0].size();
        BatchLayout layout = new BatchLayout() {
            @Override public BatchDomain domain() { return BatchDomain.ONLINE_CANDIDATE; }
            @Override public int rowCount() { return count; }
            @Override public int groupIndexAt(int row) { return row / groupSize; }
            @Override public int indexInGroupAt(int row) { return row % groupSize; }
        };
        return registry.evaluateBatchRecovering(op, new BatchOperatorCall(layout, Arrays.asList(columns)));
    }

    @Test public void reusesOverlappingPositionsAcrossThreeIndependentNodes() {
        History history = new History(5, 31, 72, 101);
        SequenceList<?> base = SequenceList.borrowed(history);
        List<?> a = select(base, 3, 1, 3);
        List<?> b = select(select(base, 1, 0, 3), 2, 1, 0);
        BatchColumn input = column(a, b, a, b);
        BatchColumn upper = batch("min", 4, input, repeat(80, 4)).values();
        BatchColumn lower = batch("max", 4, repeat(10, 4), upper).values();
        History boundaries = new History(10, 20, 60);
        BatchColumn result = batch("discrete", 4, lower, repeat(boundaries, 4)).values();
        assertEquals(Arrays.asList(3, 2, 3), result.valueAt(0));
        assertEquals(Arrays.asList(3, 1, 2), result.valueAt(1));
        assertEquals(result.valueAt(0), result.valueAt(2));
        assertEquals(result.valueAt(1), result.valueAt(3));
        assertEquals("read the three selected source positions once each", 3, history.reads);
        assertEquals("bind shared boundaries once even after min and max", 3, boundaries.reads);
        assertThrows(UnsupportedOperationException.class, () -> ((List<?>) lower.valueAt(0)).clear());
    }

    @Test public void optInOperatorsOnlyReadSelectedElementsOncePerGroup() {
        for (String op : Arrays.asList("lower", "list_concat", "log_base", "add", "sub", "mul", "div")) {
            boolean text = "lower".equals(op) || "list_concat".equals(op);
            History history = text ? new History("A", "B", "C") : new History(10, 20, 30);
            List<?> seq = select(SequenceList.borrowed(history), 2, 0, 2);
            List<Object> arguments = new ArrayList<Object>();
            arguments.add(seq);
            if (!"lower".equals(op)) arguments.add(text ? Collections.singletonList("X") : 2);
            if ("log_base".equals(op)) arguments.add(100);
            BatchColumn[] columns = new BatchColumn[arguments.size()];
            for (int i = 0; i < arguments.size(); i++) columns[i] = repeat(arguments.get(i), 8);
            BatchOperatorResult result = batch(op, 4, columns);
            assertTrue(op, result.rowFailures().isEmpty());
            assertEquals(op, 4, history.reads);
            Object expected = registry.evaluate(op, arguments);
            for (int i = 0; i < 8; i++) assertEquals(op, expected, result.values().valueAt(i));
        }
    }

    @Test public void neverMixesInputsGroupsOrBorrowedRequests() {
        History history = new History(1, 50, 80);
        List<?> a = select(SequenceList.borrowed(history), 2, 1, 2);
        List<?> b = select(SequenceList.copyOf(Arrays.asList(10, 20, 30)), 2, 1, 2);
        BatchColumn data = column(a, a, a, a, b, b, a, a);
        BatchColumn limits = column(60, 60, 25, 25, 25, 25, 25, 25);
        BatchColumn saved = batch("min", 8, data, limits).values();
        assertEquals(Arrays.asList(60, 50, 60), saved.valueAt(0));
        assertEquals(Arrays.asList(25, 25, 25), saved.valueAt(2));
        assertEquals(Arrays.asList(25, 20, 25), saved.valueAt(4));
        assertEquals(Arrays.asList(25, 25, 25), saved.valueAt(6));
        history.values[2] = 12;
        assertEquals(Arrays.asList(12, 50, 12), batch("min", 8, data, limits).values().valueAt(0));
        assertEquals(Arrays.asList(60, 50, 60), saved.valueAt(0));
    }

    @Test public void failuresUseLocalIndexAndEmptyRowsStillValidateParameters() {
        List<?> base = SequenceList.copyOf(Arrays.asList(1, Double.NaN, 3));
        List<?> good = select(base, 2, 0, 2);
        BatchColumn rows = column(select(base, 0, 1, 2), select(base, 1, 2, 0), good, good,
                Collections.emptyList(), Collections.emptyList());
        List<Integer> valid = Arrays.asList(1, 2);
        BatchOperatorResult actual = batch("discrete", 6, rows,
                column(valid, valid, valid, valid, Arrays.asList(2, 1), valid));
        assertEquals(3, actual.rowFailures().size());
        assertTrue(actual.rowFailures().get(0).getMessage().contains("index 1"));
        assertTrue(actual.rowFailures().get(1).getMessage().contains("index 0"));
        assertTrue(actual.rowFailures().get(4).getMessage().contains("increasing"));
        assertEquals(Arrays.asList(2, 1, 2), actual.values().valueAt(2));
        assertEquals(Collections.emptyList(), actual.values().valueAt(5));
    }

    @Test public void borrowedReadErrorsMatchSingleAndDoNotSkipTheNextRow() {
        List<?> base = SequenceList.borrowed(new UnreadableHistory());
        List<?> a = select(base, 0, 1, 2);
        List<?> b = select(base, 1, 0);
        BatchOperatorResult result = batch("min", 3, column(a, b, select(base, 2, 0)), repeat(9, 3));
        assertEquals(2, result.rowFailures().size());
        int row = 0;
        for (List<?> slice : Arrays.asList(a, b)) {
            RuntimeException single = assertThrows(RuntimeException.class,
                    () -> registry.evaluate("min", Arrays.<Object>asList(slice, 9)));
            RuntimeException actual = result.rowFailures().get(row++);
            assertEquals(single.getMessage(), actual.getMessage());
            assertEquals(single.getClass(), actual.getClass());
        }
        assertEquals(Arrays.asList(9, 9), result.values().valueAt(2));
    }

    @Test public void twoSequencePortsMustRemainAligned() {
        List<?> base = SequenceList.copyOf(Arrays.asList(1, 2, 3));
        List<?> a = select(base, 0, 1, 2);
        List<?> b = select(base, 2, 1, 0);
        BatchOperatorResult result = batch("sub", 4, repeat(a, 4), column(b, a, select(base, 0), b));
        assertEquals(Arrays.asList(-2L, 0L, 2L), result.values().valueAt(0));
        assertEquals(Arrays.asList(0L, 0L, 0L), result.values().valueAt(1));
        assertTrue(result.rowFailures().get(2).getMessage().contains("equal length"));
        assertEquals(result.values().valueAt(0), result.values().valueAt(3));
    }

    @Test public void anotherSliceCanReorderTheMappedValuesWithoutLosingPositions() {
        List<?> xs = SequenceList.copyOf(Arrays.asList(5, 40, 80));
        List<?> a = select(xs, 2, 0, 1);
        List<?> b = select(xs, 1, 2, 0);
        BatchColumn first = batch("min", 4, column(a, b, a, b), repeat(60, 4)).values();
        List<?> x = select((List<?>) first.valueAt(0), 1, 0);
        List<?> y = select((List<?>) first.valueAt(1), 1, 0);
        History boundaries = new History(10, 50);
        BatchColumn result = batch("discrete", 4, column(x, y, x, y), repeat(boundaries, 4)).values();
        assertEquals(Arrays.asList(0, 2), result.valueAt(0));
        assertEquals(Arrays.asList(2, 1), result.valueAt(1));
        assertEquals(2, boundaries.reads);
    }

    @Test public void disjointSelectionDoesNotAllocateAFullHistoryTable() {
        List<?> base = SequenceList.copyOf(Collections.nCopies(6, 1));
        History boundaries = new History(1, 5);
        BatchColumn rows = column(select(base, 0, 1), select(base, 2, 3), select(base, 4, 5));
        BatchOperatorResult result = batch("discrete", 3, rows, repeat(boundaries, 3));
        assertEquals(Arrays.asList(1, 1), result.values().valueAt(2));
        assertEquals(6, boundaries.reads);
    }

    @Test public void veryLongHistoryKeepsOrdinaryEvaluationEvenWithManyVisits() {
        List<?> base = SequenceList.copyOf(Collections.nCopies(5000, 1));
        History boundaries = new History(1, 5);
        Integer[] positions = new Integer[1800];
        Arrays.fill(positions, 4999);
        BatchColumn rows = repeat(select(base, positions), 3);
        BatchOperatorResult result = batch("discrete", 3, rows, repeat(boundaries, 3));
        assertEquals(Collections.nCopies(1800, 1), result.values().valueAt(2));
        assertEquals(6, boundaries.reads);
    }

    @Test public void changingBroadcastPortOrSharedBoundariesCannotReuseStaleResults() {
        List<?> base = SequenceList.copyOf(Arrays.asList(10, 20, 30));
        List<?> x = select(base, 2, 0, 2);
        BatchColumn left = column(x, 20, x, 20);
        BatchColumn right = column(20, x, 20, x);
        BatchColumn result = batch("sub", 4, left, right).values();
        assertEquals(Arrays.asList(10L, -10L, 10L), result.valueAt(0));
        assertEquals(Arrays.asList(-10L, 10L, -10L), result.valueAt(1));
        List<Integer> bounds = Arrays.asList(15, 25);
        BatchColumn limits = column(bounds, Arrays.asList(5, 50), bounds, Arrays.asList(1, 5));
        BatchColumn buckets = batch("discrete", 4, repeat(x, 4), limits).values();
        assertEquals(Arrays.asList(2, 0, 2), buckets.valueAt(0));
        assertEquals(Arrays.asList(1, 1, 1), buckets.valueAt(1));
        assertEquals(buckets.valueAt(0), buckets.valueAt(2));
        assertEquals(Arrays.asList(2, 2, 2), buckets.valueAt(3));
    }
}
