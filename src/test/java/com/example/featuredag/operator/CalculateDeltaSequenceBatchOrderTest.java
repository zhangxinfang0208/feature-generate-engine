package com.example.featuredag.operator;

import org.junit.Test;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 校验 calc_delta_seq 原生 Batch 按 Single 顺序先解析 config 再校验 base。 */
public class CalculateDeltaSequenceBatchOrderTest {
    private static final class CountingConfig extends AbstractMap<String, Object> {
        private final Map<String, Object> delegate;
        int parses;

        CountingConfig(Map<String, Object> delegate) {
            this.delegate = delegate;
        }

        @Override public Set<String> keySet() {
            parses++;
            return delegate.keySet();
        }

        @Override public Set<Entry<String, Object>> entrySet() {
            return delegate.entrySet();
        }

        @Override public boolean containsKey(Object key) {
            return delegate.containsKey(key);
        }

        @Override public Object get(Object key) {
            return delegate.get(key);
        }
    }

    private static final class FailingConfig extends AbstractMap<String, Object> {
        final RuntimeException failure;

        FailingConfig(RuntimeException failure) {
            this.failure = failure;
        }

        @Override public Set<String> keySet() {
            throw failure;
        }

        @Override public Set<Entry<String, Object>> entrySet() {
            throw failure;
        }
    }

    private static BatchColumn column(Object... rows) {
        return new ListBatchColumn(Arrays.asList(rows));
    }

    private static SequenceList<?> slice(SequenceList<?> source, int... positions) {
        return source.select(null, positions.length, i -> positions[i]);
    }

    private static BatchOperatorCall call(BatchDomain domain, int groupSize, BatchColumn... columns) {
        final int count = columns[0].size();
        return new BatchOperatorCall(new BatchLayout() {
            @Override public BatchDomain domain() { return domain; }
            @Override public int rowCount() { return count; }
            @Override public int groupIndexAt(int row) { return row / groupSize; }
            @Override public int indexInGroupAt(int row) { return row % groupSize; }
        }, Arrays.asList(columns));
    }

    private static BatchOperatorResult checkAgainstSingle(
            OperatorRegistry registry, BatchDomain domain, int groupSize, BatchColumn... columns) {
        BatchOperatorCall batchCall = call(domain, groupSize, columns);
        BatchOperatorResult result = registry.evaluateBatchRecovering("calc_delta_seq", batchCall);
        verifyAgainstSingle(registry, batchCall, result);
        return result;
    }

    private static void verifyAgainstSingle(
            OperatorRegistry registry, BatchOperatorCall batchCall, BatchOperatorResult result) {
        List<BatchColumn> columns = batchCall.arguments();
        for (int row = 0; row < batchCall.rowCount(); row++) {
            List<Object> args = new ArrayList<Object>(columns.size());
            for (BatchColumn column : columns) {
                args.add(column.valueAt(row));
            }
            RuntimeException actualFailure = result.rowFailures().get(row);
            Object expected;
            try {
                expected = registry.evaluate("calc_delta_seq", args);
            } catch (RuntimeException expectedFailure) {
                assertNotNull("row " + row + " should fail", actualFailure);
                assertEquals("row " + row + " exception type",
                        expectedFailure.getClass(), actualFailure.getClass());
                assertEquals("row " + row + " exception message",
                        expectedFailure.getMessage(), actualFailure.getMessage());
                continue;
            }
            assertNull("row " + row + " should succeed", actualFailure);
            assertEquals("row " + row + " value", expected, result.values().valueAt(row));
        }
    }

    @Test public void doubleErrorsMatchSingleAndIsolateAdjacentHealthyRowsUnderBothSwitches() {
        SequenceList<?> base = SequenceList.copyOf(Arrays.asList(2, 4, 6, 8));
        Object s0 = slice(base, 0, 1, 2);
        Object s1 = slice(base, 1, 2, 3);
        Map<String, Object> ok = Collections.<String, Object>singletonMap("divisor", 2);
        Map<String, Object> zeroDivisor = Collections.<String, Object>singletonMap("divisor", 0);
        Map<String, Object> nanDivisor = Collections.<String, Object>singletonMap("divisor", Double.NaN);
        Map<String, Object> unknownKey = Collections.<String, Object>singletonMap("unknown", 1);
        Map<String, Object> badDirection = Collections.<String, Object>singletonMap("direction", "INVALID");
        Map<String, Object> badNeedCeil = Collections.<String, Object>singletonMap("need_ceil", 2);

        BatchColumn sequences = column(s0, s0, s1, s1, s0, s0, s0, s0, s0, s0, s0);
        BatchColumn bases = column(
                Double.NaN, 10.0, Double.NaN, 10.0, Double.POSITIVE_INFINITY,
                "bad-base", Double.NaN, Double.NaN, Double.NaN, Double.NaN, 10.0);
        BatchColumn configs = column(
                zeroDivisor, ok, zeroDivisor, ok, unknownKey,
                "not-a-map", badDirection, badNeedCeil, nanDivisor, ok, ok);

        Set<Integer> expectedFailedRows = new HashSet<Integer>(Arrays.asList(0, 2, 4, 5, 6, 7, 8, 9));

        for (boolean reuse : new boolean[]{false, true}) {
            OperatorRegistry registry = OperatorRegistry.standard(reuse);
            assertEquals(BatchKernelKind.NATIVE, registry.batchKernelKind("calc_delta_seq"));
            for (BatchDomain domain : Arrays.asList(BatchDomain.ONLINE_CANDIDATE, BatchDomain.OFFLINE_ROW)) {
                BatchOperatorResult result = checkAgainstSingle(registry, domain, 11, sequences, bases, configs);
                assertEquals(expectedFailedRows, result.rowFailures().keySet());
                assertTrue(result.rowFailures().get(0).getMessage().contains("divisor must be greater than 0"));
                assertTrue(result.rowFailures().get(2).getMessage().contains("divisor must be greater than 0"));
                assertTrue(result.rowFailures().get(9).getMessage().contains("calc_delta_seq base must be finite"));
                assertEquals(Arrays.asList(4.0, 3.0, 2.0), result.values().valueAt(1));
                assertEquals(Arrays.asList(3.0, 2.0, 1.0), result.values().valueAt(3));
                assertEquals(Arrays.asList(4.0, 3.0, 2.0), result.values().valueAt(10));
                if (reuse && domain == BatchDomain.ONLINE_CANDIDATE) {
                    PositionReuseStats stats = result.positionReuseStats();
                    assertNotNull(stats);
                    assertEquals(1, stats.tables());
                    assertEquals(9, stats.visits());
                    assertEquals(4, stats.computed());
                    assertEquals(5, stats.hits());
                } else {
                    assertNull(result.positionReuseStats());
                }
            }
        }
    }

    @Test public void failFastAndRecoveringPreserveOriginalConfigFailure() {
        SequenceList<?> base = SequenceList.copyOf(Arrays.asList(1, 2, 3));
        Object s0 = slice(base, 0, 1);
        Object s1 = slice(base, 1, 2);
        Map<String, Object> ok = Collections.<String, Object>singletonMap("divisor", 2);

        for (boolean reuse : new boolean[]{false, true}) {
            OperatorRegistry registry = OperatorRegistry.standard(reuse);
            IllegalStateException custom = new IllegalStateException("custom config read error");
            FailingConfig bad = new FailingConfig(custom);

            RuntimeException singleError = assertThrows(RuntimeException.class, () ->
                    registry.evaluate("calc_delta_seq", Arrays.<Object>asList(s0, Double.NaN, bad)));
            assertSame(custom, singleError);

            BatchOperatorCall batchCall = call(BatchDomain.ONLINE_CANDIDATE, 3,
                    column(s0, s0, s1), column(10.0, Double.NaN, 10.0), column(ok, bad, ok));
            BatchOperatorResult recovering = registry.evaluateBatchRecovering("calc_delta_seq", batchCall);
            assertEquals(Collections.singleton(1), recovering.rowFailures().keySet());
            assertSame(custom, recovering.rowFailures().get(1));
            assertEquals(Arrays.asList(4.5, 4.0), recovering.values().valueAt(0));
            assertEquals(Arrays.asList(4.0, 3.5), recovering.values().valueAt(2));

            BatchOperatorEvaluationException failFast = assertThrows(BatchOperatorEvaluationException.class,
                    () -> registry.evaluateBatch("calc_delta_seq", batchCall));
            assertEquals(1, failFast.rowIndex());
            assertSame(custom, failFast.getCause());
        }
    }

    @Test public void nativeConfigParseCacheSurvivesFailuresSwitchesAndResetsPerGroupUnderBothSwitches() {
        SequenceList<?> base = SequenceList.copyOf(Arrays.asList(2, 6, 10));
        Object s = slice(base, 0, 1, 2);

        for (boolean reuse : new boolean[]{false, true}) {
            OperatorRegistry registry = OperatorRegistry.standard(reuse);
            CountingConfig cfgA = new CountingConfig(Collections.<String, Object>singletonMap("divisor", 2));
            CountingConfig cfgB = new CountingConfig(Collections.<String, Object>singletonMap("divisor", 4));
            CountingConfig cfgC = new CountingConfig(Collections.<String, Object>singletonMap("divisor", 5));
            CountingConfig badCfg = new CountingConfig(Collections.<String, Object>singletonMap("divisor", 0));

            BatchColumn sequences = column(s, s, s, s, s, s, s, s, s, s, s, s, s, s);
            BatchColumn bases = column(
                    10.0, 10.0, Double.NaN, 14.0, Double.NaN, 10.0, 10.0,
                    10.0, 10.0, 10.0, Double.NaN, 10.0, Double.NaN, 10.0);
            BatchColumn configs = column(
                    cfgA, cfgA, badCfg, cfgA, cfgA, cfgB, cfgB,
                    cfgB, cfgA, cfgA, badCfg, cfgA, cfgC, cfgC);

            BatchOperatorCall batchCall = call(
                    BatchDomain.ONLINE_CANDIDATE, 7, sequences, bases, configs);
            BatchOperatorResult result = registry.evaluateBatchRecovering("calc_delta_seq", batchCall);
            // 先在 Batch 调用结束后核对配置解析缓存次数，再逐行调用 Single 核对结果与异常。
            assertEquals("cfgA parsed once in group 0 and once after switching back in group 1", 2, cfgA.parses);
            assertEquals("cfgB parsed once in group 0 and re-parsed on group 1 boundary", 2, cfgB.parses);
            assertEquals("valid cfgC cached even when row 12 base failed, then reused on row 13", 1, cfgC.parses);
            assertEquals("failed badCfg is never cached", 2, badCfg.parses);

            verifyAgainstSingle(registry, batchCall, result);
            assertEquals(new HashSet<Integer>(Arrays.asList(2, 4, 10, 12)), result.rowFailures().keySet());
            assertTrue(result.rowFailures().get(2).getMessage().contains("divisor must be greater than 0"));
            assertTrue(result.rowFailures().get(4).getMessage().contains("calc_delta_seq base must be finite"));
            assertTrue(result.rowFailures().get(10).getMessage().contains("divisor must be greater than 0"));
            assertTrue(result.rowFailures().get(12).getMessage().contains("calc_delta_seq base must be finite"));
        }
    }

    @Test public void doubleErrorInSparseLongHistoryKeepsConfigOrderAndSparseReuse() {
        List<Integer> values = new ArrayList<Integer>(1000);
        for (int i = 0; i < 1000; i++) values.add(i);
        SequenceList<?> source = SequenceList.copyOf(values);
        SequenceList.Positions[] positions = new SequenceList.Positions[4];
        for (int t = 0; t < 4; t++) {
            final int offset = t * 16;
            positions[t] = SequenceList.Positions.matching(1000, p -> p >= offset && p < offset + 16);
        }

        Object[] seqRows = new Object[200];
        Object[] baseRows = new Object[200];
        Object[] cfgRows = new Object[200];
        Map<String, Object> ok = Collections.<String, Object>singletonMap("divisor", 2);
        Map<String, Object> bad = Collections.<String, Object>singletonMap("divisor", 0);
        Arrays.fill(seqRows, Collections.emptyList());
        Arrays.fill(baseRows, Double.valueOf(1000.0));
        Arrays.fill(cfgRows, ok);
        for (int i = 0; i < 40; i++) {
            int tag = i % 4;
            seqRows[160 + i] = source.select(positions[tag], 16, p -> { throw new AssertionError(); });
        }
        // 在探测期和稀疏命中期各插入一行双错（base=NaN 且 divisor=0）。
        baseRows[161] = Double.NaN;
        cfgRows[161] = bad;
        baseRows[166] = Double.NaN;
        cfgRows[166] = bad;

        for (boolean reuse : new boolean[]{false, true}) {
            OperatorRegistry registry = OperatorRegistry.standard(reuse);
            BatchOperatorResult result = checkAgainstSingle(registry, BatchDomain.ONLINE_CANDIDATE, 200,
                    column(seqRows), column(baseRows), column(cfgRows));
            assertEquals(new HashSet<Integer>(Arrays.asList(161, 166)), result.rowFailures().keySet());
            assertTrue(result.rowFailures().get(161).getMessage().contains("divisor must be greater than 0"));
            assertTrue(result.rowFailures().get(166).getMessage().contains("divisor must be greater than 0"));
            assertFalse(result.rowFailures().containsKey(160));
            assertFalse(result.rowFailures().containsKey(162));
            assertFalse(result.rowFailures().containsKey(167));
            if (reuse) {
                PositionReuseStats stats = result.positionReuseStats();
                assertNotNull(stats);
                assertEquals(0, stats.tables());
                assertEquals(38 * 16, stats.visits());
                assertEquals(4 * 16, stats.computed());
                assertEquals(34 * 16, stats.rowHits());
            } else {
                assertNull(result.positionReuseStats());
            }
        }
    }
}
