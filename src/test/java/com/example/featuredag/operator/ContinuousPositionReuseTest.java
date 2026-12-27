package com.example.featuredag.operator;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.*;

/** 按每行独立 Single 核对投影，不用另一个位置表作为正确性基准。 */
public class ContinuousPositionReuseTest {
    private final OperatorRegistry registry = OperatorRegistry.standard(true);

    private static BatchColumn column(Object... rows) {
        return new ListBatchColumn(Arrays.asList(rows));
    }

    private static BatchColumn repeat(Object value, int count) {
        return new ListBatchColumn(Collections.nCopies(count, value));
    }

    private static SequenceList<?> slice(SequenceList<?> source, int... positions) {
        return source.select(null, positions.length, i -> positions[i]);
    }

    private static BatchOperatorCall call(BatchDomain domain, int width, BatchColumn... columns) {
        return new BatchOperatorCall(new BatchLayout() {
            @Override public BatchDomain domain() { return domain; }
            @Override public int rowCount() { return columns[0].size(); }
            @Override public int groupIndexAt(int row) { return row / width; }
            @Override public int indexInGroupAt(int row) { return row % width; }
        }, Arrays.asList(columns));
    }

    private BatchOperatorResult check(String name, int width, BatchColumn... columns) {
        BatchOperatorCall call = call(BatchDomain.ONLINE_CANDIDATE, width, columns);
        BatchOperatorResult result = registry.evaluateBatchRecovering(name, call);
        for (int row = 0; row < call.rowCount(); row++) {
            List<Object> args = new ArrayList<Object>();
            for (BatchColumn column : columns) args.add(column.valueAt(row));
            RuntimeException failure = result.rowFailures().get(row);
            Object expected;
            try {
                expected = registry.evaluate(name, args);
            } catch (RuntimeException e) {
                assertNotNull(name, failure);
                assertEquals(e.getClass(), failure.getClass());
                assertEquals(e.getMessage(), failure.getMessage());
                continue;
            }
            assertNull(name, failure);
            assertEquals(name + " row " + row, expected, result.values().valueAt(row));
        }
        return result;
    }

    private static BatchColumn four(BatchOperatorResult result) {
        assertFalse(result.hasFailures());
        PositionReuseStats stats = result.positionReuseStats();
        assertNotNull(stats);
        assertEquals(10, stats.visits());
        assertEquals(4, stats.computed());
        assertEquals(6, stats.hits());
        assertEquals(1, stats.tables());
        return result.values();
    }

    private static BatchColumn selected(Object... values) {
        SequenceList<?> source = SequenceList.copyOf(Arrays.asList(values));
        return column(slice(source, 0, 1, 3), slice(source, 0, 2, 3), slice(source, 0, 1, 2, 3));
    }

    @Test public void everyStageComputesFourPositionsAndKeepsLogicalOrder() {
        BatchColumn times = selected(1000, 2000, 3000, 4000, Double.NaN);
        BatchColumn delta = four(check("calc_delta_seq", 3, times, repeat(6000, 3),
                repeat(Collections.singletonMap("divisor", 1000), 3)));
        assertEquals(Arrays.asList(5.0, 4.0, 2.0), delta.valueAt(0));
        assertEquals(Arrays.asList(5.0, 3.0, 2.0), delta.valueAt(1));
        assertEquals(Arrays.asList(5.0, 4.0, 3.0, 2.0), delta.valueAt(2));
        BatchColumn sum = four(check("add", 3, delta, repeat(1L, 3)));
        BatchColumn logs = four(check("log_base", 3, sum, repeat(2, 3), repeat(100, 3)));
        BatchColumn buckets = four(check("to_bigint", 3, logs));
        for (BatchColumn stage : Arrays.asList(delta, sum, logs)) {
            assertTrue(SequenceList.hasDoubles(stage.valueAt(0)));
        }
        assertTrue(SequenceList.hasLongs(buckets.valueAt(0)));
        BatchColumn ids = selected("A", "B", "C", "D", "E");
        BatchColumn tags = selected(10L, 20L, 30L, 40L, 50L);
        BatchColumn inner = four(check("zip_concat", 3, ids, tags));
        BatchColumn joined = four(check("zip_concat", 3, inner, buckets));
        BatchColumn wide = four(check("zip_concat", 3, ids, tags, buckets));
        assertEquals(Arrays.asList("A#10#2", "C#30#2", "D#40#1"), joined.valueAt(1));
        for (int i = 0; i < 3; i++) assertEquals(joined.valueAt(i), wide.valueAt(i));
        assertThrows(UnsupportedOperationException.class, () -> ((List<?>) joined.valueAt(0)).clear());
    }

    @Test public void zipRequiresEverySourceAndItsExactMappingAndDelimiter() {
        SequenceList<?> a = SequenceList.copyOf(Arrays.asList("a", "b", "c"));
        SequenceList<?> b = SequenceList.copyOf(Arrays.asList("A", "B", "C"));
        SequenceList<?> other = SequenceList.copyOf(Arrays.asList("x", "y", "z"));
        BatchColumn first = repeat(slice(a, 2, 0, 2), 6);
        Object aligned = slice(b, 2, 0, 2);
        BatchColumn second = column(aligned, slice(b, 0, 2, 0), slice(other, 2, 0, 2),
                aligned, slice(b, 1), aligned);
        Object config = Collections.singletonMap("delimiter", "_");
        BatchOperatorResult result = check("zip_concat", 6, first, second,
                column(config, config, config, Collections.singletonMap("delimiter", "-"), config, config));
        assertEquals(Collections.singleton(4), result.rowFailures().keySet());
        assertEquals(Arrays.asList("c_A", "a_C", "c_A"), result.values().valueAt(1));
        assertEquals(Arrays.asList("c_z", "a_x", "c_z"), result.values().valueAt(2));
        assertEquals(Arrays.asList("c-C", "a-A", "c-C"), result.values().valueAt(3));
        assertTrue(result.positionReuseStats().hits() > 0);
    }

    @Test public void zipIndexHashCollisionStillChecksEveryPosition() {
        int[] a = {0, 31};
        int[] b = {1, 0};
        assertEquals(Arrays.hashCode(a), Arrays.hashCode(b));
        List<Integer> values = new ArrayList<Integer>();
        for (int i = 0; i < 32; i++) values.add(i);
        SequenceList<?> xs = SequenceList.copyOf(values);
        SequenceList<?> ys = SequenceList.copyOf(Collections.nCopies(32, "y"));
        Object[] left = new Object[20];
        Object[] right = new Object[20];
        // 插入足够多的映射触发小数组迁移，再查询两个哈希相同的下标。
        for (int i = 0; i < left.length; i++) {
            int[] indices = i % 2 == 0 ? a : b;
            if (i >= 2 && i < 16) indices = new int[]{i, i + 1};
            left[i] = slice(xs, indices);
            right[i] = slice(ys, indices);
        }
        BatchColumn out = check("zip_concat", 20, column(left), column(right)).values();
        assertNotSame(out.valueAt(0), out.valueAt(1));
        assertSame(out.valueAt(0), out.valueAt(18));
        assertSame(out.valueAt(1), out.valueAt(19));
    }

    @Test public void lateZipMappingsKeepOrderDuplicatesAndGroupBoundaries() {
        SequenceList<?> xs = SequenceList.copyOf(Arrays.asList(1, 2, 3, 4));
        SequenceList<?> ys = SequenceList.copyOf(Arrays.asList("a", "b", "c", "d"));
        int[][] indices = {{0, 1, 2}, {0, 1, 2}, {0, 2, 1}, {0, 1, 1}, {0, 2, 1}, {0, 1, 1}};
        Object[] left = new Object[12];
        Object[] right = new Object[12];
        for (int i = 0; i < left.length; i++) {
            left[i] = slice(xs, indices[i % 6]);
            right[i] = slice(ys, indices[i % 6]);
        }
        BatchColumn out = check("zip_concat", 6, column(left), column(right)).values();
        for (int start : new int[]{0, 6}) {
            assertSame(out.valueAt(start + 2), out.valueAt(start + 4));
            assertSame(out.valueAt(start + 3), out.valueAt(start + 5));
            assertNotSame(out.valueAt(start + 2), out.valueAt(start + 3));
        }
        assertNotSame(out.valueAt(2), out.valueAt(8));
    }

    @Test public void baseOptionsSourceAndGroupsCannotLeak() {
        SequenceList<?> xs = SequenceList.copyOf(Arrays.asList(1, 3, 7));
        Object row = slice(xs, 2, 0, 2);
        Object a = Collections.singletonMap("divisor", 2);
        Object b = Collections.singletonMap("divisor", 4);
        Object c = Collections.singletonMap("direction", "ELEMENT_MINUS_BASE");
        Object d = Collections.singletonMap("need_ceil", 1);
        BatchOperatorResult result = check("calc_delta_seq", 4,
                column(row, row, row, row, row, row, row, slice(SequenceList.copyOf(Arrays.asList(1, 2, 3)), 2, 0, 2)),
                column(10, 10, 11, 10, 10, 10, 10, 10), column(a, a, a, b, a, c, d, a));
        assertEquals(2, result.positionReuseStats().tables());
        assertEquals(Arrays.asList(1.5, 4.5, 1.5), result.values().valueAt(0));
        assertEquals(Arrays.asList(3.5, 4.5, 3.5), result.values().valueAt(7));
        check("add", 8, repeat(1, 8), result.values());
        check("add", 8, result.values(), column(1, 1, 2, 3, 4, 5, 6, 7));
    }

    @Test public void equalDivisorsStillRespectDirectionAndRounding() {
        SequenceList<?> source = SequenceList.copyOf(Arrays.asList(1, 3, 7));
        Object row = slice(source, 0, 1, 2);
        Map<String, Object> normal = Collections.<String, Object>singletonMap("divisor", 2);
        Map<String, Object> reversed = new HashMap<String, Object>(normal);
        reversed.put("direction", "ELEMENT_MINUS_BASE");
        Map<String, Object> rounded = new HashMap<String, Object>(normal);
        rounded.put("need_ceil", 1);
        BatchOperatorResult result = check("calc_delta_seq", 5,
                column(row, row, row, row, slice(source, 0, 1, 2)), repeat(10, 5),
                column(normal, normal, reversed, rounded, Collections.singletonMap("divisor", 2.0)));
        assertEquals(9, result.positionReuseStats().computed());
        assertEquals(6, result.positionReuseStats().hits());
    }

    @Test public void errorsKeepCurrentIndexAndNeverPoisonAnotherRow() {
        SequenceList<?> xs = SequenceList.copyOf(Arrays.asList(2, Double.NaN, 5));
        BatchColumn data = column(slice(xs, 2, 2, 0), slice(xs, 0, 1), slice(xs, 1, 0), slice(xs, 0, 2));
        for (BatchOperatorResult result : Arrays.asList(check("calc_delta_seq", 4, data, repeat(7, 4)),
                check("to_bigint", 4, data))) {
            assertEquals(2, result.rowFailures().size());
            assertTrue(result.rowFailures().get(1).getMessage().contains("index 1"));
            assertTrue(result.rowFailures().get(2).getMessage().contains("index 0"));
            assertTrue(result.positionReuseStats().hits() > 0);
        }
        SequenceList<?> events = SequenceList.copyOf(Arrays.asList("x", Collections.emptyMap(), "z"));
        check("zip_concat", 4, data, column(slice(events, 2, 2, 0), slice(events, 0, 1),
                slice(events, 1, 0), slice(events, 0, 2)));
    }

    @Test public void switchAndOfflineDomainKeepNativeFallback() {
        BatchColumn data = selected(1, 2, 3, 4, 5);
        for (BatchDomain domain : BatchDomain.values()) {
            OperatorRegistry operators = OperatorRegistry.standard(domain != BatchDomain.ONLINE_CANDIDATE);
            for (String name : Arrays.asList("calc_delta_seq", "to_bigint", "zip_concat")) {
                BatchColumn[] columns = "to_bigint".equals(name) ? new BatchColumn[]{data} :
                        new BatchColumn[]{data, "zip_concat".equals(name) ? data : repeat(8, 3)};
                assertEquals(BatchKernelKind.NATIVE, operators.batchKernelKind(name));
                BatchOperatorResult result = operators.evaluateBatch(name, call(domain, 3, columns));
                assertNull(result.positionReuseStats());
            }
        }
    }

    @Test public void concurrentLongHistoriesPromoteAndSeedWithoutRetainingBorrowedInput() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Callable<Void>> tasks = new ArrayList<Callable<Void>>();
            for (int seed = 0; seed < 12; seed++) {
                final int id = seed;
                tasks.add(() -> {
                    Random random = new Random(id);
                    List<Double> input = new ArrayList<Double>();
                    for (int i = 0; i < 130; i++) input.add(random.nextDouble() * 100);
                    SequenceList<?> base = SequenceList.borrowed(input);
                    Object[] rows = new Object[16];
                    for (int i = 0; i < rows.length; i++) {
                        int[] indices = new int[30];
                        for (int j = 1; j < indices.length; j++) indices[j] = random.nextInt(130);
                        rows[i] = slice(base, indices);
                    }
                    BatchOperatorResult delta = check("calc_delta_seq", 16, column(rows), repeat(101, 16));
                    assertEquals(1, delta.positionReuseStats().tables());
                    assertTrue(SequenceList.hasDoubles(delta.values().valueAt(0)));
                    double expected = 101 - input.get(0);
                    input.clear();
                    assertEquals(expected, SequenceList.doubleAt(delta.values().valueAt(0), 0), 0);
                    BatchColumn sum = check("add", 16, repeat(1, 16), delta.values()).values();
                    BatchColumn log = check("log_base", 16, sum, repeat(1.3, 16), repeat(100, 16)).values();
                    check("to_bigint", 16, log);
                    return null;
                });
            }
            for (Future<Void> task : pool.invokeAll(tasks)) task.get();
        } finally {
            pool.shutdownNow();
        }
    }
}
