package com.example.featuredag.api;

import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.CacheKind;
import com.example.featuredag.runtime.CacheStats;
import com.example.featuredag.runtime.ExecutionDiagnostics;
import com.example.featuredag.runtime.NodeExecutionSnapshot;
import com.example.featuredag.runtime.OperatorInvocationKind;
import com.example.featuredag.runtime.RuntimeTracePrinter;
import org.junit.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * 验证原生整行缓存与位置复用可同时生效，按独立计数检查实际工作量。
 */
public class PositionReuseReviewTest {
    private static final String DELTA = "calc_delta_seq(slice_by_indices(xs,idx),anchor)";
    private static final int ROWS = 100;

    private static String source(String name, String scope, String type, String shape) {
        return "{\"definition_type\":\"BASE\",\"name\":\"" + name
                + "\",\"entity_scopes\":[\"" + scope + "\"],\"type\":\"" + type
                + "\",\"value_shape\":\"" + shape + "\"},";
    }

    private static String model(String sources, String type, String expression) {
        return "{\"feature_set_name\":\"review\",\"version\":\"1\",\"features\":[" + sources
                + "{\"definition_type\":\"DERIVED\",\"name\":\"out\",\"type\":\"" + type
                + "\",\"value_shape\":\"SEQUENCE\",\"expression\":\"" + expression + "\"}]}";
    }

    private static String deltaModel(String indexScope) {
        return model(source("xs", "USER", "DOUBLE", "SEQUENCE")
                + source("idx", indexScope, "INT", "SEQUENCE")
                + source("anchor", "ITEM", "DOUBLE", "SCALAR"), "DOUBLE", DELTA);
    }

    private static InitOptions.Builder options(boolean enabled) {
        return InitOptions.builder().environment(ExecutionEnvironment.ONLINE).fusionEnabled(false)
                .propagateMissingInputs(true).standalonePositionReuseEnabled(enabled);
    }

    private static List<Integer> first(int n) {
        List<Integer> positions = new ArrayList<Integer>(n);
        for (int i = 0; i < n; i++) positions.add(i);
        return positions;
    }

    private static List<?> run(FeatureDagEngine engine, Map<String, List<?>> shared,
            Map<String, List<?>> columns) {
        List<String> ids = new ArrayList<String>();
        for (int i = 0; i < ROWS; i++) ids.add("i" + i);
        OnlineColumnarGenerateRequest request = OnlineColumnarGenerateRequest.borrowed(
                "review", shared, ids, columns);
        List<?> result = engine.generateColumnarResult(request).candidateFeatureColumns().get("out");
        assertEquals(ROWS, result.size());
        return result;
    }

    /** 共享的原始数值固定为 1，每次实际进入时间差换算时计数。 */
    private static final class Meter extends Number {
        private static final long serialVersionUID = 1L;
        int count;
        @Override public int intValue() { return 1; }
        @Override public long longValue() { return 1L; }
        @Override public float floatValue() { return 1f; }
        @Override public double doubleValue() { count++; return 1.0; }
        @Override public String toString() { return "1"; }
    }

    @Test public void returningToEquivalentDeltaOptionsReusesShortDenseAndSparseResults() {
        String json = model(source("xs", "USER", "DOUBLE", "SEQUENCE")
                + source("idx", "ITEM", "INT", "SEQUENCE")
                + source("cfg", "ITEM", "OBJECT", "SCALAR"), "DOUBLE",
                "calc_delta_seq(slice_by_indices(xs,idx),10,cfg)");
        AtomicReference<ExecutionDiagnostics> diag = new AtomicReference<ExecutionDiagnostics>();
        FeatureDagEngine engine = FeatureDagEngine.init(json, options(true).runtimeObserver(diag::set).build());
        for (int length : new int[]{32, 365, 1000}) {
            int active = length == 1000 ? 40 : ROWS;
            Meter meter = new Meter();
            List<List<Integer>> indices = new ArrayList<List<Integer>>();
            List<Map<String, Object>> configs = new ArrayList<Map<String, Object>>();
            for (int i = 0; i < ROWS; i++) {
                indices.add(first(i < active ? 16 : 0));
                // 前两行绑定 A，第三行使用 B，后续 A 使用新的配置对象和等价的数值载体。
                Map<String, Object> config = new LinkedHashMap<String, Object>();
                if (i > 2) config.put("divisor", 2.0);
                else config.put("divisor", i == 2 ? 3 : 2);
                configs.add(config);
            }
            Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>();
            columns.put("idx", indices);
            columns.put("cfg", configs);
            List<?> out = run(engine, Collections.<String, List<?>>singletonMap(
                    "xs", Collections.nCopies(length, meter)), columns);
            for (int row = 0; row < ROWS; row++) {
                assertEquals(Collections.nCopies(row < active ? 16 : 0, row == 2 ? 3.0 : 4.5), out.get(row));
            }
            assertEquals("history length " + length, 32, meter.count);
            checkNativeCounts(diag.get(), active * 16, 32);
            assertEquals(length != 1000, diag.get().cacheStats().containsKey(CacheKind.STANDALONE_POSITION));
        }
    }

    private static int deltaComputations(boolean enabled, boolean alternating) {
        AtomicReference<String> trace = new AtomicReference<String>();
        FeatureDagEngine engine = FeatureDagEngine.init(deltaModel("USER"), options(enabled)
                .runtimeTraceObserver((id, plan, result) ->
                        trace.set(RuntimeTracePrinter.print(id, plan, result, 80))).build());
        Meter meter = new Meter();
        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        shared.put("xs", Collections.nCopies(1000, meter));
        shared.put("idx", first(50));
        List<Double> anchors = new ArrayList<Double>();
        for (int i = 0; i < ROWS; i++) {
            boolean special = alternating ? i % 2 == 1 : i < 2;
            anchors.add(special ? 6001.0 : 6000.0);
        }
        List<?> out = run(engine, shared, Collections.<String, List<?>>singletonMap("anchor", anchors));
        for (int i = 0; i < ROWS; i++) {
            assertEquals(Collections.nCopies(50, anchors.get(i) - 1.0), out.get(i));
        }
        if (enabled) {
            // 两行先建表时，第二行的 50 项已计入位置命中，不得再计入整行命中。
            String expected = alternating ? "standaloneTables=0 standaloneRowHits=4900"
                    : "standaloneTables=1 standaloneRowHits=4850";
            assertTrue(trace.get().contains("standalonePositions=5000 standaloneComputed=100 " + expected));
        } else {
            assertFalse(trace.get().contains("standalonePositions="));
        }
        return meter.count;
    }

    @Test public void deltaKeepsWholeRowCacheWhenTwoRareRowsComeFirst() {
        int before = deltaComputations(false, false);
        assertEquals(100, before);
        assertEquals("同一份切片仅有两个基准", before, deltaComputations(true, false));
    }

    @Test public void deltaKeepsWholeRowCacheWhenAnchorsAlternate() {
        int before = deltaComputations(false, true);
        assertEquals(100, before);
        assertEquals("时间基准交替时也要复用整行", before, deltaComputations(true, true));
    }

    private static final class History extends AbstractList<String> implements RandomAccess {
        int reads;
        @Override public int size() { return 1000; }
        @Override public String get(int i) { reads++; return "a" + i; }
    }

    private static int zipReads(boolean enabled) {
        String json = model(source("xs", "USER", "STRING", "SEQUENCE")
                + source("ys", "USER", "STRING", "SEQUENCE")
                + source("idx", "USER", "INT", "SEQUENCE")
                + source("cfg", "ITEM", "OBJECT", "SCALAR"), "STRING",
                "zip_concat(slice_by_indices(xs,idx),slice_by_indices(ys,idx),cfg)");
        AtomicReference<ExecutionDiagnostics> diag = new AtomicReference<ExecutionDiagnostics>();
        FeatureDagEngine engine = FeatureDagEngine.init(json, options(enabled).runtimeObserver(diag::set).build());
        History history = new History();
        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        shared.put("xs", history);
        shared.put("ys", Collections.nCopies(1000, "v"));
        shared.put("idx", first(50));
        List<Map<String, String>> configs = new ArrayList<Map<String, String>>();
        for (int i = 0; i < ROWS; i++) {
            configs.add(Collections.singletonMap("delimiter", i < 2 ? "|" : "#"));
        }
        List<?> out = run(engine, shared, Collections.<String, List<?>>singletonMap("cfg", configs));
        for (int i = 0; i < ROWS; i++) {
            List<?> row = (List<?>) out.get(i);
            assertEquals(50, row.size());
            for (int j = 0; j < 50; j++) {
                assertEquals("a" + j + (i < 2 ? "|" : "#") + "v", row.get(j));
            }
        }
        if (enabled) checkNativeCounts(diag.get(), 5000, history.reads);
        return history.reads;
    }

    @Test public void zipKeepsWholeRowCacheWhenDelimiterChanges() {
        int before = zipReads(false);
        assertEquals(100, before);
        assertEquals("同一对切片仅有两个分隔符", before, zipReads(true));
    }

    private static void checkNativeCounts(ExecutionDiagnostics diag, int visited, int computed) {
        int matched = 0;
        for (NodeExecutionSnapshot node : diag.nodes()) {
            if (node.operatorInvocationKind() != OperatorInvocationKind.BATCH_NATIVE) continue;
            assertEquals(visited, node.inputCount());
            assertEquals(computed, node.uniqueInputCount());
            matched++;
        }
        assertEquals(1, matched);
    }

    @Test public void nativeCountsIncludeNarrowRowsBeforePositionReuseStarts() {
        AtomicReference<ExecutionDiagnostics> diag = new AtomicReference<ExecutionDiagnostics>();
        FeatureDagEngine engine = FeatureDagEngine.init(deltaModel("ITEM"), options(true)
                .runtimeObserver(diag::set).build());
        Meter meter = new Meter();
        List<List<Integer>> indices = new ArrayList<List<Integer>>();
        for (int i = 0; i < ROWS; i++) indices.add(first(i < 50 ? 9 : 21));
        Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>();
        columns.put("anchor", Collections.nCopies(ROWS, 6000.0));
        columns.put("idx", indices);
        List<?> out = run(engine, Collections.<String, List<?>>singletonMap(
                "xs", Collections.nCopies(1000, meter)), columns);
        for (int i = 0; i < ROWS; i++) {
            assertEquals(Collections.nCopies(indices.get(i).size(), 5999.0), out.get(i));
        }
        assertEquals(50 * 9 + 21, meter.count);
        checkNativeCounts(diag.get(), 50 * 9 + 50 * 21, meter.count);
    }

    @Test public void sparseAndDenseMatchesKeepValuesAndOnlyBuildUsefulTables() {
        String indices = "find_indices(tags,key)";
        String delta = "calc_delta_seq(slice_by_indices(xs," + indices + "),6000)";
        String json = model(source("xs", "USER", "DOUBLE", "SEQUENCE")
                + source("ids", "USER", "STRING", "SEQUENCE")
                + source("tags", "USER", "STRING", "SEQUENCE")
                + source("key", "ITEM", "STRING", "SCALAR"), "STRING",
                "zip_concat(slice_by_indices(ids," + indices + "),to_bigint(log_base(add("
                        + delta + ",1),2,10000)))");
        AtomicReference<ExecutionDiagnostics> diag = new AtomicReference<ExecutionDiagnostics>();
        FeatureDagEngine engine = FeatureDagEngine.init(json, options(true).runtimeObserver(diag::set).build());
        for (int length : new int[]{1000, 4096}) {
            int width = length / ROWS + 1;
            Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
            List<String> tags = new ArrayList<String>();
            List<String> ids = new ArrayList<String>();
            List<String> expected = new ArrayList<String>();
            for (int i = 0; i < length; i++) {
                tags.add(i < width ? "hit" : "other");
                ids.add("id" + i);
                if (i < width) expected.add("id" + i + "#12");
            }
            shared.put("xs", Collections.nCopies(length, 1.0));
            shared.put("tags", tags);
            shared.put("ids", ids);
            for (int active : new int[]{2, ROWS}) {
                List<String> keys = new ArrayList<String>();
                for (int i = 0; i < ROWS; i++) keys.add(i < active ? "hit" : "absent");
                List<?> out = run(engine, shared, Collections.<String, List<?>>singletonMap("key", keys));
                for (int i = 0; i < ROWS; i++) {
                    assertEquals(i < active ? expected : Collections.emptyList(), out.get(i));
                }
                assertEquals(0, diag.get().fusedPhysicalNodeCount());
                CacheStats tables = diag.get().cacheStats().get(CacheKind.STANDALONE_POSITION);
                if (active == ROWS) {
                    assertNotNull(tables);
                    assertEquals(5, tables.puts());
                } else {
                    assertNull(tables);
                }
                int tracked = 0;
                for (NodeExecutionSnapshot node : diag.get().nodes()) {
                    if (node.inputCount() == 0) continue;
                    assertEquals(active * width, node.inputCount());
                    if (active == ROWS) assertEquals(width, node.uniqueInputCount());
                    tracked++;
                }
                assertEquals(5, tracked);
            }
        }
    }

    @Test public void traceReportsNativePositionReuse() {
        AtomicReference<String> trace = new AtomicReference<String>();
        AtomicReference<ExecutionDiagnostics> diag = new AtomicReference<ExecutionDiagnostics>();
        FeatureDagEngine engine = FeatureDagEngine.init(deltaModel("ITEM"), options(true)
                .runtimeObserver(diag::set)
                .runtimeTraceObserver((id, plan, result) ->
                        trace.set(RuntimeTracePrinter.print(id, plan, result, 80))).build());
        Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>();
        columns.put("anchor", Collections.nCopies(ROWS, 6000.0));
        columns.put("idx", Collections.nCopies(ROWS, first(50)));
        List<?> out = run(engine, Collections.<String, List<?>>singletonMap(
                "xs", Collections.nCopies(1000, 1.0)), columns);
        assertEquals(Collections.nCopies(ROWS, Collections.nCopies(50, 5999.0)), out);
        int matched = 0;
        for (NodeExecutionSnapshot node : diag.get().nodes()) {
            if (node.operatorInvocationKind() != OperatorInvocationKind.BATCH_NATIVE) continue;
            CacheStats stats = node.cacheStats().get(CacheKind.STANDALONE_POSITION);
            assertNotNull(stats);
            assertEquals(4950L, stats.hits());
            assertEquals(5000, node.inputCount());
            assertEquals(50, node.uniqueInputCount());
            matched++;
        }
        assertEquals(1, matched);
        assertTrue("原生节点命中但未打印位置统计", trace.get().contains(
                "standalonePositions=5000 standaloneComputed=50 standaloneTables=1"));
    }
}
