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

    @Test public void sparseFocusScenarioCoversFrontBackNormalAndSwappedForDeltaAndZip() {
        List<Integer> timeData = new ArrayList<Integer>(1000);
        List<String> idData = new ArrayList<String>(1000);
        List<Long> tagData = new ArrayList<Long>(1000);
        for (int i = 0; i < 1000; i++) {
            timeData.add(i * 10);
            idData.add("id" + i);
            tagData.add(Long.valueOf(i % 4));
        }
        SequenceList<?> times = SequenceList.copyOf(timeData);
        SequenceList<?> ids = SequenceList.copyOf(idData);
        SequenceList<?> tags = SequenceList.copyOf(tagData);
        SequenceList.Positions[] sharedPositions = new SequenceList.Positions[4];
        for (int t = 0; t < 4; t++) {
            final int offset = t * 16;
            sharedPositions[t] = SequenceList.Positions.matching(1000, p -> p >= offset && p < offset + 16);
        }
        Map<String, Object> deltaConfig = new HashMap<String, Object>();
        deltaConfig.put("divisor", 3600);
        deltaConfig.put("need_ceil", 1);
        OperatorRegistry disabled = OperatorRegistry.standard(false);

        for (int start : new int[]{0, 160}) {
            for (boolean swapSecondAndFifth : new boolean[]{false, true}) {
                for (boolean sharedIndices : new boolean[]{true, false}) {
                    Object[] timeRows = new Object[200];
                    Object[] idRows = new Object[200];
                    Object[] tagRows = new Object[200];
                    Arrays.fill(timeRows, Collections.emptyList());
                    Arrays.fill(idRows, Collections.emptyList());
                    Arrays.fill(tagRows, Collections.emptyList());
                    for (int i = 0; i < 40; i++) {
                        int tag = (swapSecondAndFifth ? (i == 1 ? 4 : i == 4 ? 1 : i) : i) % 4;
                        final int offset = tag * 16;
                        if (sharedIndices) {
                            SequenceList.Positions pos = sharedPositions[tag];
                            timeRows[start + i] = times.select(pos, 16, j -> { throw new AssertionError(); });
                            idRows[start + i] = ids.select(pos, 16, j -> { throw new AssertionError(); });
                            tagRows[start + i] = tags.select(pos, 16, j -> { throw new AssertionError(); });
                        } else {
                            timeRows[start + i] = times.select(null, 16, j -> offset + j);
                            idRows[start + i] = ids.select(null, 16, j -> offset + j);
                            tagRows[start + i] = tags.select(null, 16, j -> offset + j);
                        }
                    }

                    BatchColumn timeColumn = column(timeRows);
                    BatchColumn idColumn = column(idRows);
                    BatchColumn tagColumn = column(tagRows);
                    BatchColumn baseColumn = repeat(Double.valueOf(20000.0), 200);
                    BatchColumn configColumn = repeat(deltaConfig, 200);

                    BatchOperatorResult delta = check("calc_delta_seq", 200, timeColumn, baseColumn, configColumn);
                    PositionReuseStats deltaStats = delta.positionReuseStats();
                    assertNotNull(deltaStats);
                    assertEquals(0, deltaStats.tables());
                    assertEquals(0, deltaStats.lookups());
                    assertEquals(40 * 16, deltaStats.visits());
                    assertEquals(4 * 16, deltaStats.computed());
                    assertEquals(36 * 16, deltaStats.rowHits());

                    BatchOperatorResult zip = check("zip_concat", 200, idColumn, tagColumn);
                    PositionReuseStats zipStats = zip.positionReuseStats();
                    assertNotNull(zipStats);
                    assertEquals(0, zipStats.tables());
                    assertEquals(0, zipStats.lookups());
                    assertEquals(40 * 16, zipStats.visits());
                    assertEquals(4 * 16, zipStats.computed());
                    assertEquals(36 * 16, zipStats.rowHits());

                    // 开关默认关闭时保持等价结果且不输出位置复用统计。
                    BatchOperatorResult disabledDelta = disabled.evaluateBatch("calc_delta_seq",
                            call(BatchDomain.ONLINE_CANDIDATE, 200, timeColumn, baseColumn, configColumn));
                    assertNull(disabledDelta.positionReuseStats());
                    BatchOperatorResult disabledZip = disabled.evaluateBatch("zip_concat",
                            call(BatchDomain.ONLINE_CANDIDATE, 200, idColumn, tagColumn));
                    assertNull(disabledZip.positionReuseStats());
                    for (int row = 0; row < 200; row++) {
                        assertEquals(disabledDelta.values().valueAt(row), delta.values().valueAt(row));
                        assertEquals(disabledZip.values().valueAt(row), zip.values().valueAt(row));
                    }
                }
            }
        }
    }

    @Test public void sparseZipAndDeltaIsolateGroupsParametersAndFailures() {
        List<Object> timeData = new ArrayList<Object>(1000);
        List<Object> idData = new ArrayList<Object>(1000);
        List<Object> tagData = new ArrayList<Object>(1000);
        for (int i = 0; i < 1000; i++) {
            timeData.add(Double.valueOf(i));
            idData.add("id" + i);
            tagData.add("t" + i);
        }
        timeData.set(999, Double.NaN);
        tagData.set(999, Collections.emptyMap());
        SequenceList<?> times = SequenceList.copyOf(timeData);
        SequenceList<?> ids = SequenceList.copyOf(idData);
        SequenceList<?> tags = SequenceList.copyOf(tagData);

        Object[] timeRows = new Object[400];
        Object[] idRows = new Object[400];
        Object[] tagRows = new Object[400];
        Object[] baseRows = new Object[400];
        Object[] delimiterRows = new Object[400];
        Arrays.fill(timeRows, Collections.emptyList());
        Arrays.fill(idRows, Collections.emptyList());
        Arrays.fill(tagRows, Collections.emptyList());
        Arrays.fill(baseRows, Double.valueOf(5000.0));
        Map<String, Object> defaultDelim = Collections.<String, Object>singletonMap("delimiter", "#");
        Map<String, Object> altDelim = Collections.<String, Object>singletonMap("delimiter", "|");
        Arrays.fill(delimiterRows, defaultDelim);

        // 两组各 200 候选、40 非空（第一组在组首，第二组在组尾），包含参数切换（含同对象原生缓存复用）与重复失败行。
        int[] starts = {0, 360};
        for (int g = 0; g < starts.length; g++) {
            int start = starts[g];
            for (int i = 0; i < 40; i++) {
                final int offset = i % 4 * 16;
                timeRows[start + i] = times.select(null, 16, j -> offset + j);
                idRows[start + i] = ids.select(null, 16, j -> offset + j);
                tagRows[start + i] = tags.select(null, 16, j -> offset + j);
            }
            // 同一个切片对象配不同参数出现两次，走原生整行缓存且不污染稀疏索引。
            Object altTime = times.select(null, 16, j -> j);
            Object altId = ids.select(null, 16, j -> j);
            Object altTag = tags.select(null, 16, j -> j);
            timeRows[start + 10] = altTime;
            timeRows[start + 11] = altTime;
            baseRows[start + 10] = Double.valueOf(9000.0);
            baseRows[start + 11] = Double.valueOf(9000.0);
            idRows[start + 10] = altId;
            idRows[start + 11] = altId;
            tagRows[start + 10] = altTag;
            tagRows[start + 11] = altTag;
            delimiterRows[start + 10] = altDelim;
            delimiterRows[start + 11] = altDelim;

            // 失败行连续出现两次，均需按切片内下标报错且不污染稀疏索引。
            for (int badRow : new int[]{start + 20, start + 21}) {
                timeRows[badRow] = times.select(null, 16, j -> j == 3 ? 999 : j);
                idRows[badRow] = ids.select(null, 16, j -> j == 3 ? 999 : j);
                tagRows[badRow] = tags.select(null, 16, j -> j == 3 ? 999 : j);
            }
        }

        BatchOperatorResult delta = check("calc_delta_seq", 200, column(timeRows), column(baseRows));
        assertEquals(4, delta.rowFailures().size());
        assertEquals(0, delta.positionReuseStats().tables());
        // 每组 38 个健康非空行：4 个基础映射 + 1 个异参切片计算，共 5 * 16 = 80；其余 33 行均命中（含 1 行原生缓存命中）。
        assertEquals(2 * 38 * 16, delta.positionReuseStats().visits());
        assertEquals(2 * 5 * 16, delta.positionReuseStats().computed());
        assertEquals(2 * 33 * 16, delta.positionReuseStats().rowHits());

        BatchOperatorResult zip = check("zip_concat", 200,
                column(idRows), column(tagRows), column(delimiterRows));
        assertEquals(4, zip.rowFailures().size());
        assertEquals(0, zip.positionReuseStats().tables());
        assertEquals(2 * 38 * 16, zip.positionReuseStats().visits());
        assertEquals(2 * 5 * 16, zip.positionReuseStats().computed());
        assertEquals(2 * 33 * 16, zip.positionReuseStats().rowHits());
    }

    @Test public void consecutiveNativeCacheReusesRepeatsAndDetectsEveryKeyChange() {
        List<?> empty = Collections.emptyList();
        List<String> a = Arrays.asList("a1", "a2");
        List<String> aCopy = Arrays.asList("a1", "a2");
        List<String> b = Arrays.asList("b1", "b2");
        List<String> bCopy = Arrays.asList("b1", "b2");
        List<String> c = Arrays.asList("c1", "c2");
        List<String> cOther = Arrays.asList("x1", "x2");
        Map<String, Object> hash = Collections.<String, Object>singletonMap("delimiter", "#");
        Map<String, Object> pipe1 = Collections.<String, Object>singletonMap("delimiter", "|");
        Map<String, Object> pipe2 = Collections.<String, Object>singletonMap("delimiter", "|");

        BatchColumn zipLeft = column(
                empty, empty, empty, empty, a, a, a, aCopy, a, a, a, a, a, a, a, a);
        BatchColumn zipRight = column(
                empty, empty, empty, empty, b, b, b, b, bCopy, b, b, b, b, b, b, b);
        BatchColumn zipThird = column(
                hash, hash, c, hash, pipe1, pipe2, hash, hash, hash, c, c, cOther, hash, hash, hash, hash);
        BatchOperatorResult zip = check("zip_concat", 14, zipLeft, zipRight, zipThird);
        assertEquals(Collections.singleton(2), zip.rowFailures().keySet());
        BatchColumn zipOut = zip.values();
        assertSame(zipOut.valueAt(4), zipOut.valueAt(5));
        assertNotSame(zipOut.valueAt(6), zipOut.valueAt(7));
        assertNotSame(zipOut.valueAt(6), zipOut.valueAt(8));
        assertSame(zipOut.valueAt(9), zipOut.valueAt(10));
        assertSame(zipOut.valueAt(6), zipOut.valueAt(12));
        assertSame(zipOut.valueAt(6), zipOut.valueAt(13));
        assertNotSame(zipOut.valueAt(6), zipOut.valueAt(14));
        assertSame(zipOut.valueAt(14), zipOut.valueAt(15));
        assertEquals(0, zip.positionReuseStats().tables());
        assertEquals(0, zip.positionReuseStats().lookups());
        assertEquals(24, zip.positionReuseStats().visits());
        assertEquals(14, zip.positionReuseStats().computed());
        assertEquals(10, zip.positionReuseStats().rowHits());

        BatchOperatorResult emptyZip = check("zip_concat", 4, repeat(empty, 4), repeat(empty, 4));
        assertFalse(emptyZip.hasFailures());
        assertNull(emptyZip.positionReuseStats());

        List<Double> nums = Arrays.asList(0.0, 2.0);
        List<Double> numsCopy = Arrays.asList(0.0, 2.0);
        Map<String, Object> div2 = Collections.<String, Object>singletonMap("divisor", 2);
        Map<String, Object> div2Copy = Collections.<String, Object>singletonMap("divisor", 2.0);
        Map<String, Object> div4 = Collections.<String, Object>singletonMap("divisor", 4);
        Map<String, Object> badCfg = Collections.<String, Object>singletonMap("divisor", 0);

        BatchColumn deltaSeq = column(
                empty, empty, empty, empty, empty, nums, nums, nums, nums, nums, numsCopy, nums, nums, nums, nums);
        BatchColumn deltaBase = column(
                0.0, 0.0, Double.NaN, 0.0, 0.0, 0.0, 0.0, -0.0, -0.0, -0.0, -0.0, 0.0, 0.0, 0.0, 0.0);
        BatchColumn deltaCfg = column(
                div2, div2, div2, badCfg, div2, div2, div2Copy, div2, div2, div4, div4, div2, div2, div2, div2);
        BatchOperatorResult delta = check("calc_delta_seq", 13, deltaSeq, deltaBase, deltaCfg);
        assertEquals(2, delta.rowFailures().size());
        assertTrue(delta.rowFailures().containsKey(2));
        assertTrue(delta.rowFailures().containsKey(3));
        BatchColumn deltaOut = delta.values();
        assertEquals(Double.doubleToRawLongBits(0.0),
                Double.doubleToRawLongBits(((Double) ((List<?>) deltaOut.valueAt(5)).get(0)).doubleValue()));
        assertSame(deltaOut.valueAt(5), deltaOut.valueAt(6));
        assertNotSame(deltaOut.valueAt(5), deltaOut.valueAt(7));
        assertEquals(Double.doubleToRawLongBits(-0.0),
                Double.doubleToRawLongBits(((Double) ((List<?>) deltaOut.valueAt(7)).get(0)).doubleValue()));
        assertSame(deltaOut.valueAt(7), deltaOut.valueAt(8));
        assertNotSame(deltaOut.valueAt(9), deltaOut.valueAt(10));
        assertSame(deltaOut.valueAt(5), deltaOut.valueAt(11));
        assertSame(deltaOut.valueAt(5), deltaOut.valueAt(12));
        assertNotSame(deltaOut.valueAt(5), deltaOut.valueAt(13));
        assertSame(deltaOut.valueAt(13), deltaOut.valueAt(14));
        assertEquals(0, delta.positionReuseStats().tables());
        assertEquals(0, delta.positionReuseStats().lookups());
        assertEquals(20, delta.positionReuseStats().visits());
        assertEquals(10, delta.positionReuseStats().computed());
        assertEquals(10, delta.positionReuseStats().rowHits());

        BatchOperatorResult emptyDelta = check("calc_delta_seq", 4,
                repeat(empty, 4), repeat(0.0, 4), repeat(div2, 4));
        assertFalse(emptyDelta.hasFailures());
        assertNull(emptyDelta.positionReuseStats());

        OperatorRegistry disabled = OperatorRegistry.standard(false);
        BatchOperatorResult disabledZip = disabled.evaluateBatchRecovering("zip_concat",
                call(BatchDomain.ONLINE_CANDIDATE, 14, zipLeft, zipRight, zipThird));
        assertNull(disabledZip.positionReuseStats());
        assertEquals(zip.rowFailures().keySet(), disabledZip.rowFailures().keySet());
        for (int i = 0; i < zipLeft.size(); i++) {
            if (!zip.rowFailures().containsKey(i)) assertEquals(disabledZip.values().valueAt(i), zipOut.valueAt(i));
        }
        BatchOperatorResult disabledDelta = disabled.evaluateBatchRecovering("calc_delta_seq",
                call(BatchDomain.ONLINE_CANDIDATE, 13, deltaSeq, deltaBase, deltaCfg));
        assertNull(disabledDelta.positionReuseStats());
        assertEquals(delta.rowFailures().keySet(), disabledDelta.rowFailures().keySet());
        for (int i = 0; i < deltaSeq.size(); i++) {
            if (!delta.rowFailures().containsKey(i)) {
                assertEquals(disabledDelta.values().valueAt(i), deltaOut.valueAt(i));
            }
        }
    }
}
