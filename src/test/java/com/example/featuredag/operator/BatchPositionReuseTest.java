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
    private final OperatorRegistry registry = OperatorRegistry.standard(true);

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

    @Test public void rareCandidateCannotPinHistoryAndBoxedCapsCanMatchByValue() {
        for (int rare : new int[]{0, 99, -1}) {
            History history = new History(Collections.nCopies(1000, 300).toArray());
            Integer[] indices = new Integer[50];
            for (int i = 0; i < indices.length; i++) indices[i] = i;
            List<?> row = select(SequenceList.borrowed(history), indices);
            Object[] caps = new Object[100];
            for (int i = 0; i < caps.length; i++) caps[i] = Integer.valueOf(i == rare ? 260 : 250);
            BatchOperatorResult result = batch("min", 100, repeat(row, 100), column(caps));
            assertFalse(result.hasFailures());
            for (int i = 0; i < caps.length; i++) {
                assertEquals(Collections.nCopies(50, caps[i]), result.values().valueAt(i));
            }
            assertEquals(rare < 0 ? 50 : 100, history.reads);
            PositionReuseStats stats = result.positionReuseStats();
            assertEquals(5000, stats.visits());
            assertEquals(history.reads, stats.computed());
            assertEquals(5000 - history.reads, stats.hits());
            assertEquals(1, stats.tables());
        }
    }

    @Test public void shortHistoryCanReplaceAnUnconfirmedBinding() {
        History history = new History(10, 20, 30);
        List<?> row = select(SequenceList.borrowed(history), 0, 1, 2);
        BatchOperatorResult result = batch("min", 5, repeat(row, 5), column(10, 25, 25, 25, 25));
        assertEquals(Arrays.asList(10, 10, 10), result.values().valueAt(0));
        assertEquals(Arrays.asList(10, 20, 25), result.values().valueAt(4));
        assertEquals(6, history.reads);
        assertEquals(2, result.positionReuseStats().tables());
    }

    @Test public void differentNumericCarriersAndSignedZerosDoNotCollide() {
        List<?> row = select(SequenceList.copyOf(Arrays.asList(300, 300)), 0, 1);
        Object[] caps = {250, 250L, 250.0, 250.0f, 250};
        BatchColumn values = batch("min", 5, repeat(row, 5), column(caps)).values();
        for (int i = 0; i < caps.length; i++) {
            assertEquals(Arrays.asList(caps[i], caps[i]), values.valueAt(i));
        }
        BatchColumn signed = batch("min", 4, repeat(row, 4), column(-0.0, 0.0, 0.0f, -0.0)).values();
        assertEquals(Arrays.asList(-0.0, -0.0), signed.valueAt(0));
        assertEquals(Arrays.asList(0.0, 0.0), signed.valueAt(1));
        assertEquals(Arrays.asList(0.0f, 0.0f), signed.valueAt(2));
    }

    @Test public void aSingleNonEmptyRowCannotAllocateALongHistoryTable() {
        for (int length : new int[]{1000, 4096}) {
            List<?> base = SequenceList.copyOf(Collections.nCopies(length, 5));
            Integer[] indices = new Integer[length / 100 + 1];
            for (int i = 0; i < indices.length; i++) indices[i] = i;
            Object[] rows = new Object[100];
            Arrays.fill(rows, Collections.emptyList());
            rows[0] = select(base, indices);
            BatchOperatorResult result = batch("min", 100, column(rows), repeat(3, 100));
            assertEquals(Collections.nCopies(indices.length, 3), result.values().valueAt(0));
            assertEquals(Collections.emptyList(), result.values().valueAt(99));
            assertEquals(0, result.positionReuseStats().tables());
            assertEquals(indices.length, result.positionReuseStats().computed());
        }
    }

    @Test public void twoSparseMatchesDoNotAllocateLongTablesAtEitherEnd() {
        for (int length : new int[]{1000, 4096}) {
            SequenceList<?> base = SequenceList.copyOf(Collections.nCopies(length, 5));
            int width = length / 100 + 1;
            for (int first : new int[]{0, 98}) {
                Object[] rows = new Object[100];
                Arrays.fill(rows, Collections.emptyList());
                rows[first] = base.select(null, width, i -> i);
                rows[first + 1] = base.select(null, width, i -> i);
                BatchOperatorResult result = batch("min", 100, column(rows), repeat(3, 100));
                assertFalse(result.hasFailures());
                for (int row = 0; row < rows.length; row++) {
                    int count = row == first || row == first + 1 ? width : 0;
                    assertEquals(Collections.nCopies(count, 3), result.values().valueAt(row));
                }
                PositionReuseStats stats = result.positionReuseStats();
                assertEquals(0, stats.tables());
                assertEquals(0, stats.lookups());
                assertEquals(2 * width, stats.visits());
                assertEquals(stats.visits(), stats.computed() + stats.rowHits());
                assertEquals(width, stats.rowHits());
            }
        }
    }

    @Test public void sparseDecisionResetsPerGroupAndChecksTheWholeMapping() {
        List<Integer> values = new ArrayList<Integer>();
        for (int i = 0; i < 1000; i++) values.add(i);
        SequenceList<?> base = SequenceList.copyOf(values);
        List<?> slice = base.select(null, 11, i -> i);
        Object[] rows = new Object[200];
        Arrays.fill(rows, 0, 100, Collections.emptyList());
        rows[0] = slice;
        rows[1] = base.select(null, 11, i -> i == 10 ? 999 : i);
        rows[2] = slice;
        Arrays.fill(rows, 100, 200, slice);
        Object[] caps = new Object[200];
        Arrays.fill(caps, 1000);
        caps[2] = 0;
        BatchOperatorResult result = batch("min", 100, column(rows), column(caps));
        assertEquals(999, ((List<?>) result.values().valueAt(1)).get(10));
        assertEquals(Collections.nCopies(11, 0), result.values().valueAt(2));
        assertEquals(slice, result.values().valueAt(199));
        assertEquals(1, result.positionReuseStats().tables());
        assertEquals(44, result.positionReuseStats().computed());
    }

    @Test public void unknownColumnIsReadOnceInOrderAndOrdinaryRowsAreCounted() {
        SequenceList<?> base = SequenceList.copyOf(Collections.nCopies(1000, 5));
        List<?> slice = base.select(null, 11, i -> i);
        final int[] next = {0};
        BatchColumn input = new BatchColumn() {
            @Override public int size() { return 100; }
            @Override public Object valueAt(int row) {
                assertEquals(next[0]++, row);
                return row == 0 || row == 99 ? Arrays.asList(1, 2) : slice;
            }
        };
        BatchOperatorResult result = batch("min", 100, input, repeat(3, 100));
        assertEquals(100, next[0]);
        assertFalse(result.hasFailures());
        assertEquals(0, result.positionReuseStats().tables());
        assertEquals(98 * 11 + 4, result.positionReuseStats().visits());
        assertEquals(11 + 4, result.positionReuseStats().computed());
        assertEquals(Collections.nCopies(11, 3), result.values().valueAt(98));
        assertEquals(Arrays.asList(1, 2), result.values().valueAt(99));
    }

    @Test public void lateOverlapPromotesOnlyWithinTheSameGroup() {
        List<?> base = SequenceList.copyOf(Collections.nCopies(1000, 5));
        Object[] rows = new Object[200];
        for (int i = 0; i < rows.length; i++) {
            Integer[] indices = new Integer[11];
            for (int j = 0; j < indices.length; j++) indices[j] = (i * 11 + j) % 1000;
            rows[i] = select(base, indices);
        }
        // 每组 1100 次访问，最后 100 个位置绕回本组的起点。
        BatchOperatorResult wrapped = batch("min", 100, column(rows), repeat(4, 200));
        assertEquals(2, wrapped.positionReuseStats().tables());
        assertEquals(2000, wrapped.positionReuseStats().computed());
        assertEquals(200, wrapped.positionReuseStats().hits());
        // 两组分别保留 90 个互不重叠的切片，即使跨组下标重复也不能建表。
        Arrays.fill(rows, 90, 100, Collections.emptyList());
        Arrays.fill(rows, 190, 200, Collections.emptyList());
        BatchOperatorResult disjoint = batch("min", 100, column(rows), repeat(4, 200));
        assertEquals(0, disjoint.positionReuseStats().tables());
        assertEquals(1980, disjoint.positionReuseStats().computed());
        Arrays.fill(rows, 1, 200, Collections.emptyList());
        rows[100] = rows[0];
        BatchOperatorResult grouped = batch("min", 100, column(rows), repeat(4, 200));
        assertEquals(0, grouped.positionReuseStats().tables());
        assertEquals(22, grouped.positionReuseStats().computed());
    }

    @Test public void alternatingProbesIsolateGroupsParametersAndFailures() {
        Object[] data = Collections.nCopies(100, (Object) 100).toArray();
        data[99] = Double.NaN;
        SequenceList<?> base = SequenceList.copyOf(Arrays.asList(data));
        List<?> a = base.select(null, 16, i -> i);
        List<?> b = base.select(null, 16, i -> i + 50);
        Object[] rows = new Object[32];
        Object[] caps = new Object[32];
        for (int i = 0; i < rows.length; i++) {
            rows[i] = i % 2 == 0 ? a : b;
            caps[i] = i < 2 ? 5 : i < 16 ? 10 : 20;
        }
        rows[4] = base.select(null, 16, i -> 84 + i);
        BatchOperatorResult result = batch("min", 16, column(rows), column(caps));
        assertEquals(1, result.rowFailures().size());
        assertTrue(result.rowFailures().get(4).getMessage().contains("index 15"));
        for (int i = 0; i < rows.length; i++) {
            if (i != 4) assertEquals(Collections.nCopies(16, caps[i]), result.values().valueAt(i));
        }
        // The two early rows with a different cap must not seed the first group's table.
        assertEquals(2, result.positionReuseStats().tables());
        assertEquals(6 * 16, result.positionReuseStats().computed());
    }

    @Test public void rotatingDisjointSlicesReuseEverySuccessfulProbeAcrossNodes() {
        Object[] data = new Object[365];
        for (int i = 0; i < data.length; i++) data[i] = i;
        for (int labels : new int[]{4, 8, 9, 10, 16, 22}) {
            History history = new History(data);
            SequenceList<?> base = SequenceList.borrowed(history);
            Object[] rows = new Object[200];
            for (int row = 0; row < rows.length; row++) {
                final int offset = row % labels * 16;
                rows[row] = base.select(null, 16, i -> offset + i);
            }
            BatchOperatorResult min = batch("min", 200, column(rows), repeat(210, 200));
            BatchOperatorResult max = batch("max", 200, min.values(), repeat(10, 200));
            assertEquals(labels * 16, history.reads);
            for (BatchOperatorResult stage : Arrays.asList(min, max)) {
                assertFalse(stage.hasFailures());
                assertEquals(1, stage.positionReuseStats().tables());
                assertEquals(labels * 16, stage.positionReuseStats().computed());
                assertEquals(3200 - labels * 16, stage.positionReuseStats().hits());
            }
            for (int row = 0; row < rows.length; row++) {
                List<?> values = (List<?>) max.values().valueAt(row);
                assertEquals(16, values.size());
                for (int i = 0; i < 16; i++) {
                    assertEquals(Math.max(10, Math.min(210, row % labels * 16 + i)), values.get(i));
                }
            }
        }
    }

    @Test public void earlyProbesCountTowardsTableAdmission() {
        SequenceList<?> base = SequenceList.copyOf(Collections.nCopies(100, 4));
        Object[] rows = new Object[40];
        Arrays.fill(rows, Collections.emptyList());
        for (int i = 0; i < 11; i++) {
            final int offset = i % 9 * 10;
            rows[i] = base.select(null, 10, j -> offset + j);
        }
        BatchOperatorResult result = batch("min", 40, column(rows), repeat(3, 40));
        assertEquals(1, result.positionReuseStats().tables());
        assertEquals(90, result.positionReuseStats().computed());
        assertEquals(20, result.positionReuseStats().hits());
    }

    @Test public void sparseRowsLearnMappingsAfterTheFirstRepeatAtEitherEndOfAGroup() {
        Object[] data = new Object[1000];
        for (int i = 0; i < data.length; i++) data[i] = i;
        History history = new History(data);
        SequenceList<?> source = SequenceList.borrowed(history);
        Object[] rows = new Object[400];
        Arrays.fill(rows, Collections.emptyList());
        for (int start : new int[]{0, 360}) {
            for (int i = 0; i < 40; i++) {
                final int offset = (i == 1 ? 4 : i == 4 ? 1 : i) % 4 * 16;
                rows[start + i] = source.select(null, 16, j -> offset + j);
            }
        }
        BatchOperatorResult result = batch("min", 200, column(rows), repeat(1000, rows.length));
        assertFalse(result.hasFailures());
        assertEquals(128, history.reads);
        assertEquals(0, result.positionReuseStats().tables());
        assertEquals(2 * (640 - 64), result.positionReuseStats().rowHits());
        for (int i = 0; i < rows.length; i++) assertEquals(rows[i], result.values().valueAt(i));
    }

    @Test public void sparseOverlapLearnsExactOrderButNeverCachesFailuresOrDifferentParameters() {
        Object[] data = new Object[100];
        for (int i = 0; i < data.length; i++) data[i] = i;
        data[99] = Double.NaN;
        SequenceList<?> source = SequenceList.copyOf(Arrays.asList(data));
        Object[] rows = new Object[40];
        Arrays.fill(rows, Collections.emptyList());
        rows[0] = select(source, 0, 1, 2);
        rows[1] = select(source, 0, 2, 1);
        rows[2] = select(source, 0, 2, 1);
        rows[3] = select(source, 0, 2, 1);
        rows[4] = select(source, 0, 2, 2);
        rows[5] = select(source, 0, 2, 2);
        rows[6] = select(source, 0, 99, 1);
        rows[7] = select(source, 0, 99, 1);
        rows[8] = select(source, 0, 2, 1);
        Object[] caps = new Object[40];
        Arrays.fill(caps, 10);
        caps[2] = 0;
        BatchOperatorResult result = batch("min", 40, column(rows), column(caps));
        assertEquals(2, result.rowFailures().size());
        for (int i : new int[]{6, 7}) assertTrue(result.rowFailures().get(i).getMessage().contains("index 1"));
        assertEquals(Arrays.asList(0, 0, 0), result.values().valueAt(2));
        assertEquals(Arrays.asList(0, 2, 1), result.values().valueAt(3));
        assertEquals(Arrays.asList(0, 2, 2), result.values().valueAt(5));
        assertEquals(Arrays.asList(0, 2, 1), result.values().valueAt(8));
        assertEquals(9, result.positionReuseStats().rowHits());
        assertEquals(0, result.positionReuseStats().tables());
    }

    @Test public void sparseBudgetIncludesProbesAndKeepsEarlierHitsWhenFull() {
        // 虚拟列无法预估后续访问量。每种映射占 16 项，80 项底表只允许记住前 5 种。
        SequenceList<?> source = SequenceList.copyOf(Collections.nCopies(80, 5));
        int[] offsets = {0, 0, 1, 2, 3, 4, 5, 5, 1, 0};
        BatchColumn input = new BatchColumn() {
            @Override public int size() { return offsets.length; }
            @Override public Object valueAt(int row) {
                return source.select(null, 16, i -> offsets[row] + i);
            }
        };
        BatchOperatorResult result = batch("min", 10, input, repeat(4, 10));
        assertFalse(result.hasFailures());
        assertEquals(0, result.positionReuseStats().tables());
        assertEquals(3 * 16, result.positionReuseStats().rowHits());
        assertEquals(7 * 16, result.positionReuseStats().computed());
        for (int i = 0; i < offsets.length; i++) {
            assertEquals(Collections.nCopies(16, 4), result.values().valueAt(i));
        }
    }

    @Test public void sparseRotationChecksCompleteIndicesAcrossManyProbes() {
        SequenceList<?> base = SequenceList.copyOf(Collections.nCopies(1000, 4));
        Object[] rows = new Object[200];
        Arrays.fill(rows, Collections.emptyList());
        for (int i = 0; i < 40; i++) {
            final int offset = i % 16 * 16;
            rows[i] = base.select(null, 16, j -> offset + j);
        }
        rows[40] = base.select(null, 16, j -> j == 15 ? 0 : j);
        BatchOperatorResult result = batch("min", 200, column(rows), repeat(3, 200));
        assertEquals(0, result.positionReuseStats().tables());
        assertEquals(24 * 16, result.positionReuseStats().rowHits());
        assertEquals(17 * 16, result.positionReuseStats().computed());
    }

    @Test public void overlapAcrossBitmapWordsReusesOnlyMatchingIndices() {
        Object[] data = new Object[130];
        for (int i = 0; i < data.length; i++) data[i] = i;
        History history = new History(data);
        List<?> base = SequenceList.borrowed(history);
        List<?> a = select(base, 0, 63, 64, 129);
        List<?> b = select(base, 128, 65, 129, 63);
        Object[] rows = new Object[40];
        Arrays.fill(rows, b);
        rows[0] = a;
        rows[2] = select(base, 65, 128, 63, 129);
        BatchOperatorResult result = batch("min", 40, column(rows), repeat(200, 40));
        assertEquals(Arrays.asList(128, 65, 129, 63), result.values().valueAt(1));
        assertEquals(Arrays.asList(65, 128, 63, 129), result.values().valueAt(2));
        assertEquals(6, history.reads);
        assertEquals(1, result.positionReuseStats().tables());
        assertEquals(154, result.positionReuseStats().hits());
    }

    @Test public void promotionKeepsTheProbeRowReusableAcrossIndependentNodes() {
        History history = new History(Collections.nCopies(1000, 40).toArray());
        Integer[] indices = new Integer[50];
        for (int i = 0; i < indices.length; i++) indices[i] = i;
        List<?> input = select(SequenceList.borrowed(history), indices);
        BatchOperatorResult upper = batch("min", 100, repeat(input, 100), repeat(80, 100));
        BatchOperatorResult lower = batch("max", 100, repeat(10, 100), upper.values());
        BatchOperatorResult buckets = batch("discrete", 100, lower.values(), repeat(Arrays.asList(10, 50), 100));
        for (BatchOperatorResult result : Arrays.asList(upper, lower, buckets)) {
            assertEquals(5000, result.positionReuseStats().visits());
            assertEquals(50, result.positionReuseStats().computed());
            assertSame(result.values().valueAt(0), result.values().valueAt(99));
        }
        assertEquals(50, history.reads);
        assertEquals(Collections.nCopies(50, 1), buckets.values().valueAt(0));
    }

    @Test public void failureWhilePromotingDoesNotChangePreviousRowOrCacheBadPosition() {
        Object[] data = Collections.nCopies(70, (Object) 100).toArray();
        data[69] = Double.NaN;
        List<?> base = SequenceList.copyOf(Arrays.asList(data));
        List<?> good = select(base, 0, 1, 2);
        Object[] rows = new Object[30];
        Arrays.fill(rows, good);
        rows[1] = select(base, 0, 69, 2);
        rows[2] = select(base, 69, 0, 1);
        BatchOperatorResult result = batch("min", 30, column(rows), repeat(80, 30));
        assertEquals(Arrays.asList(80, 80, 80), result.values().valueAt(0));
        assertEquals(result.values().valueAt(0), result.values().valueAt(3));
        assertEquals(2, result.rowFailures().size());
        assertTrue(result.rowFailures().get(1).getMessage().contains("index 1"));
        assertTrue(result.rowFailures().get(2).getMessage().contains("index 0"));
        assertEquals(5, result.positionReuseStats().computed());
    }

    @Test public void sparseHashCollisionsAndMultiMappingSpilloverKeepExactOrder() {
        Object[] data = new Object[120];
        for (int i = 0; i < data.length; i++) data[i] = i;

        // 路径 A：提前重复进入稀疏模式，随后学习超过小容量上限的 23 种映射（含 10 组哈希冲突、乱序、重复下标和更长切片），触发扩容及换组隔离。
        History growHistory = new History(data);
        SequenceList<?> growSource = SequenceList.borrowed(growHistory);
        int[][] distinct = new int[23][];
        for (int i = 0; i < 10; i++) {
            int[] first = {i * 2, 31};
            int[] second = {i * 2 + 1, 0};
            assertEquals(Arrays.hashCode(first), Arrays.hashCode(second));
            distinct[i * 2] = first;
            distinct[i * 2 + 1] = second;
        }
        distinct[20] = new int[]{31, 0};
        distinct[21] = new int[]{0, 0};
        distinct[22] = new int[]{0, 31, 1};

        Object[] rows = new Object[160];
        Arrays.fill(rows, Collections.emptyList());
        rows[0] = growSource.select(null, distinct[0].length, j -> distinct[0][j]);
        rows[1] = growSource.select(null, distinct[0].length, j -> distinct[0][j]);
        for (int i = 1; i < distinct.length; i++) {
            final int[] indices = distinct[i];
            rows[i + 1] = growSource.select(null, indices.length, j -> indices[j]);
        }
        for (int i = 0; i < distinct.length; i++) {
            final int[] indices = distinct[i];
            rows[24 + i] = growSource.select(null, indices.length, j -> indices[j]);
        }
        rows[47] = growSource.select(null, distinct[22].length, j -> distinct[22][j]);
        // 第二组使用相同冲突下标，必须重新读取且不复用第一组索引。
        rows[80] = growSource.select(null, 2, j -> distinct[0][j]);
        rows[81] = growSource.select(null, 2, j -> distinct[1][j]);
        rows[82] = growSource.select(null, 2, j -> distinct[0][j]);
        rows[83] = growSource.select(null, 2, j -> distinct[1][j]);

        BatchOperatorResult grown = batch("min", 80, column(rows), repeat(1000, rows.length));
        assertFalse(grown.hasFailures());
        assertEquals(51, growHistory.reads);
        assertEquals(0, grown.positionReuseStats().tables());
        assertEquals(0, grown.positionReuseStats().lookups());
        assertEquals(107, grown.positionReuseStats().visits());
        assertEquals(51, grown.positionReuseStats().computed());
        assertEquals(56, grown.positionReuseStats().rowHits());
        for (int i = 0; i < rows.length; i++) assertEquals("row " + i, rows[i], grown.values().valueAt(i));

        // 路径 B：首次重复前已积累 10 个互不相交探测行，进入稀疏模式时直接建哈希表索引，再核对哈希冲突与重排。
        History probeHistory = new History(data);
        SequenceList<?> probeSource = SequenceList.borrowed(probeHistory);
        Object[] probeRows = new Object[80];
        Arrays.fill(probeRows, Collections.emptyList());
        for (int i = 0; i < 10; i++) {
            final int a = i * 2;
            final int b = 31 + i * 2;
            probeRows[i] = probeSource.select(null, 2, j -> j == 0 ? a : b);
        }
        probeRows[10] = probeSource.select(null, 2, j -> j == 0 ? 0 : 31);
        probeRows[11] = probeSource.select(null, 2, j -> j == 0 ? 1 : 0);
        probeRows[12] = probeSource.select(null, 2, j -> j == 0 ? 1 : 0);
        probeRows[13] = probeSource.select(null, 2, j -> j == 0 ? 0 : 31);
        probeRows[14] = probeSource.select(null, 2, j -> j == 0 ? 18 : 49);
        probeRows[15] = probeSource.select(null, 2, j -> j == 0 ? 31 : 0);
        probeRows[16] = probeSource.select(null, 2, j -> j == 0 ? 31 : 0);

        BatchOperatorResult probed = batch("min", 80, column(probeRows), repeat(1000, probeRows.length));
        assertFalse(probed.hasFailures());
        assertEquals(24, probeHistory.reads);
        assertEquals(0, probed.positionReuseStats().tables());
        assertEquals(0, probed.positionReuseStats().lookups());
        assertEquals(34, probed.positionReuseStats().visits());
        assertEquals(24, probed.positionReuseStats().computed());
        assertEquals(10, probed.positionReuseStats().rowHits());
        for (int i = 0; i < probeRows.length; i++) assertEquals("probe row " + i, probeRows[i], probed.values().valueAt(i));
    }

    @Test public void sparseBudgetEnforcedAfterSpillingToSparseIndexAndFailuresDoNotSpendBudget() {
        Object[] data = new Object[70];
        for (int i = 0; i < data.length; i++) data[i] = i;
        data[69] = Double.NaN;
        SequenceList<?> source = SequenceList.copyOf(Arrays.asList(data));
        // 70 项底表、每行 7 项最多记住 10 种映射；第 9 种起迁入哈希表索引，失败行不占预算，第 11 种超预算。
        final int[] offsets = {0, 0, 1, 2, 3, 4, 5, 6, 7, 8, -1, 9, 10, 10, 9, 0, 8, -1};
        BatchColumn input = new BatchColumn() {
            @Override public int size() { return offsets.length; }
            @Override public Object valueAt(int row) {
                int offset = offsets[row];
                if (offset < 0) return source.select(null, 7, i -> i == 6 ? 69 : i);
                return source.select(null, 7, i -> offset + i);
            }
        };
        BatchOperatorResult result = batch("min", offsets.length, input, repeat(100, offsets.length));
        assertEquals(2, result.rowFailures().size());
        assertTrue(result.rowFailures().get(10).getMessage().contains("index 6"));
        assertTrue(result.rowFailures().get(17).getMessage().contains("index 6"));
        for (int row = 0; row < offsets.length; row++) {
            if (offsets[row] < 0) continue;
            List<Integer> expected = new ArrayList<Integer>(7);
            for (int j = 0; j < 7; j++) expected.add(offsets[row] + j);
            assertEquals("row " + row, expected, result.values().valueAt(row));
        }
        assertEquals(0, result.positionReuseStats().tables());
        assertEquals(0, result.positionReuseStats().lookups());
        assertEquals(16 * 7, result.positionReuseStats().visits());
        assertEquals(12 * 7, result.positionReuseStats().computed());
        assertEquals(4 * 7, result.positionReuseStats().rowHits());
    }
}
