package com.example.featuredag.api;

import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.CacheKind;
import com.example.featuredag.runtime.ExecutionDiagnostics;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** 通过公共入口验证原生短表的替换、乱序标签及 ZIP 的输出快照。 */
public class PositionReuseBoundaryTest {
    private static String source(String name, String scope, String type, String shape) {
        return "{\"definition_type\":\"BASE\",\"name\":\"" + name
                + "\",\"entity_scopes\":[\"" + scope + "\"],\"type\":\"" + type
                + "\",\"value_shape\":\"" + shape + "\"},";
    }

    private static String output(String name, String type, String expression, int limit) {
        return "{\"definition_type\":\"DERIVED\",\"name\":\"" + name
                + "\",\"type\":\"" + type + "\",\"value_shape\":\"SEQUENCE\","
                + (limit == 0 ? "" : "\"seq_max_length\":" + limit + ",")
                + "\"expression\":\"" + expression + "\"}";
    }

    private final AtomicReference<ExecutionDiagnostics> diagnostics = new AtomicReference<ExecutionDiagnostics>();

    private FeatureDagEngine engine(String fields) {
        return FeatureDagEngine.init("{\"feature_set_name\":\"bounds\",\"version\":\"1\",\"features\":[" + fields + "]}",
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).propagateMissingInputs(true)
                        .standalonePositionReuseEnabled(true)
                        .fusionEnabled(false).runtimeObserver(diagnostics::set).build());
    }

    private static List<Integer> indices(int size) {
        List<Integer> list = new ArrayList<Integer>();
        for (int i = 0; i < size; i++) list.add(i);
        return list;
    }

    private static OnlineColumnarGenerateRequest request(Map<String, List<?>> shared, String name, List<?> column) {
        List<String> ids = new ArrayList<String>();
        for (int i = 0; i < column.size(); i++) ids.add("item" + i);
        return OnlineColumnarGenerateRequest.borrowed("test", shared, ids,
                Collections.<String, List<?>>singletonMap(name, column));
    }

    private static final String ZIP = "zip_concat(slice_by_indices(xs,idx),slice_by_indices(ys,idx),cfg)";
    private static final String ZIP_INPUTS = source("xs", "USER", "STRING", "SEQUENCE")
            + source("ys", "USER", "STRING", "SEQUENCE") + source("idx", "USER", "INT", "SEQUENCE")
            + source("cfg", "ITEM", "OBJECT", "SCALAR");

    @Test public void zipSharesOnlyDetachedResultsOfTheRightLength() {
        FeatureDagEngine engine = engine(ZIP_INPUTS + output("full", "STRING", ZIP, 0) + ","
                + output("shorter", "STRING", ZIP, 3));
        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        List<String> xs = new ArrayList<String>();
        for (int i = 0; i < 1000; i++) xs.add("x" + i);
        shared.put("xs", xs);
        shared.put("ys", Collections.nCopies(1000, "y"));
        List<Integer> idx = indices(500);
        idx.set(0, 499);
        shared.put("idx", idx);
        Map<String, String> cfg = Collections.singletonMap("delimiter", "|");
        OnlineColumnarGenerateRequest input = request(shared, "cfg", Collections.nCopies(100, cfg));
        Map<String, List<?>> columns = engine.generateColumnarResult(input).candidateFeatureColumns();
        List<?> full = columns.get("full");
        List<?> shorter = columns.get("shorter");
        assertEquals(100, full.size());
        for (int row = 1; row < 100; row++) {
            assertSame(full.get(0), full.get(row));
            assertSame(shorter.get(0), shorter.get(row));
        }
        List<Map<String, List<?>>> rows = engine.generateColumnar(input).candidateFeatureValues();
        assertSame(rows.get(0).get("full"), rows.get(99).get("full"));
        assertNotSame(full.get(0), rows.get(0).get("full"));
        xs.clear();
        idx.clear();
        List<?> result = (List<?>) full.get(0);
        assertFalse(result instanceof OperatorSequence);
        assertEquals(500, result.size());
        for (int i = 0; i < 500; i++) assertEquals("x" + (i == 0 ? 499 : i) + "|y", result.get(i));
        assertEquals(Arrays.asList("x499|y", "x1|y", "x2|y"), shorter.get(0));
        assertThrows(UnsupportedOperationException.class, result::clear);
    }

    private static final class Meter extends Number {
        private static final long serialVersionUID = 1L;
        int calls;
        @Override public int intValue() { return 1; }
        @Override public long longValue() { return 1L; }
        @Override public float floatValue() { return 1f; }
        @Override public double doubleValue() { calls++; return 1.0; }
    }

    private static List<String> sparseKeys(int start, boolean earlyRepeat) {
        List<String> keys = new ArrayList<String>(Collections.nCopies(200, "miss"));
        for (int i = 0; i < 40; i++) keys.set(start + i, "k" + i % 4);
        if (earlyRepeat) Collections.swap(keys, start + 1, start + 4);
        return keys;
    }

    private static List<String> sparseTags() {
        List<String> tags = new ArrayList<String>(Collections.nCopies(1000, "unused"));
        for (int i = 0; i < 64; i++) tags.set(i, "k" + i / 16);
        return tags;
    }

    @Test public void sparseDeltaReadsEachTagOnceEvenWhenTheFirstTwoKeysMatch() {
        FeatureDagEngine engine = engine(source("xs", "USER", "DOUBLE", "SEQUENCE")
                + source("tags", "USER", "STRING", "SEQUENCE") + source("key", "ITEM", "STRING", "SCALAR")
                + output("out", "DOUBLE", "calc_delta_seq(slice_by_indices(xs,find_indices(tags,key)),10)", 0));
        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        shared.put("tags", sparseTags());
        for (int start : new int[]{0, 160}) {
            for (boolean early : new boolean[]{false, true}) {
                Meter meter = new Meter();
                shared.put("xs", Collections.nCopies(1000, meter));
                List<?> rows = engine.generateColumnarResult(request(shared, "key", sparseKeys(start, early)))
                        .candidateFeatureColumns().get("out");
                for (int i = 0; i < 200; i++) {
                    int width = i >= start && i < start + 40 ? 16 : 0;
                    assertEquals(Collections.nCopies(width, 9.0), rows.get(i));
                }
                assertEquals(64, meter.calls);
            }
        }
    }

    @Test public void deltaKeepsFirstRowWhenAnotherShortBindingTakesOver() {
        FeatureDagEngine engine = engine(source("xs", "USER", "DOUBLE", "SEQUENCE")
                + source("idx", "USER", "INT", "SEQUENCE") + source("anchor", "ITEM", "DOUBLE", "SCALAR")
                + output("out", "DOUBLE", "calc_delta_seq(slice_by_indices(xs,idx),anchor)", 0));
        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        shared.put("idx", indices(8));
        for (String order : Arrays.asList("ABBA", "ABAB", "AABB")) {
            Meter meter = new Meter();
            shared.put("xs", Collections.nCopies(8, meter));
            List<Double> anchors = new ArrayList<Double>();
            for (int i = 0; i < order.length(); i++) anchors.add(order.charAt(i) == 'A' ? 10.0 : 20.0);
            List<?> out = engine.generateColumnarResult(request(shared, "anchor", anchors))
                    .candidateFeatureColumns().get("out");
            for (int i = 0; i < 4; i++) assertEquals(Collections.nCopies(8, anchors.get(i) - 1), out.get(i));
            assertEquals(order, 16, meter.calls);
        }
    }

    @Test public void zipKeepsDelimiterSpecificProjectionAfterReplacement() {
        FeatureDagEngine engine = engine(ZIP_INPUTS + output("out", "STRING", ZIP, 0));
        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        shared.put("xs", Collections.nCopies(8, "x"));
        shared.put("ys", Collections.nCopies(8, "y"));
        shared.put("idx", indices(8));
        Map<String, String> a = Collections.singletonMap("delimiter", "|");
        Map<String, String> b = Collections.singletonMap("delimiter", "-");
        List<?> out = engine.generateColumnarResult(request(shared, "cfg", Arrays.asList(a, b, b, a)))
                .candidateFeatureColumns().get("out");
        assertEquals(Collections.nCopies(8, "x|y"), out.get(0));
        assertEquals(Collections.nCopies(8, "x-y"), out.get(1));
        assertSame(out.get(1), out.get(2));
        assertSame(out.get(0), out.get(3));
    }

    @Test public void alternatingTagsReuseSuccessfulRowsWithoutChangingOrder() {
        String expression = "calc_delta_seq(slice_by_indices(xs,find_indices(tags,key)),10)";
        FeatureDagEngine engine = engine(source("xs", "USER", "INT", "SEQUENCE")
                + source("tags", "USER", "STRING", "SEQUENCE") + source("key", "ITEM", "STRING", "SCALAR")
                + output("out", "DOUBLE", expression, 0));
        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        shared.put("xs", indices(365));
        List<String> tags = new ArrayList<String>();
        for (int i = 0; i < 365; i++) tags.add("k" + i / 16);
        shared.put("tags", tags);
        for (boolean cyclic : new boolean[]{true, false}) {
            List<String> keys = new ArrayList<String>();
            for (int i = 0; i < 200; i++) keys.add("k" + (cyclic ? i % 4 : i / 50));
            List<?> rows = engine.generateColumnarResult(request(shared, "key", keys))
                    .candidateFeatureColumns().get("out");
            for (int i = 0; i < 200; i++) {
                int start = (cyclic ? i % 4 : i / 50) * 16;
                List<?> row = (List<?>) rows.get(i);
                assertEquals(16, row.size());
                for (int j = 0; j < 16; j++) assertEquals(10.0 - start - j, row.get(j));
            }
            assertNotNull(diagnostics.get().cacheStats().get(CacheKind.STANDALONE_POSITION));
            assertEquals(3136, diagnostics.get().cacheStats().get(CacheKind.STANDALONE_POSITION).hits());
        }
    }

    @Test public void sparseAlternatingTagsReuseEitherEarlierMappingWithoutBuildingTable() {
        FeatureDagEngine engine = engine(source("xs", "USER", "DOUBLE", "SEQUENCE")
                + source("tags", "USER", "STRING", "SEQUENCE") + source("key", "ITEM", "STRING", "SCALAR")
                + output("out", "DOUBLE", "calc_delta_seq(slice_by_indices(xs,find_indices(tags,key)),10)", 0));
        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        List<String> tags = new ArrayList<String>(Collections.nCopies(1000, "unused"));
        for (int i = 0; i < 32; i++) tags.set(i, i < 16 ? "A" : "B");
        shared.put("tags", tags);
        for (int rare : new int[]{0, 1}) {
            Meter meter = new Meter();
            List<Number> xs = new ArrayList<Number>(Collections.<Number>nCopies(1000, meter));
            xs.set(16, 3.0);
            shared.put("xs", xs);
            List<String> keys = new ArrayList<String>(Collections.nCopies(200, "miss"));
            for (int i = 0; i < 40; i++) keys.set(i, i == rare ? "B" : "A");
            List<?> rows = engine.generateColumnarResult(request(shared, "key", keys))
                    .candidateFeatureColumns().get("out");
            for (int i = 0; i < 200; i++) {
                List<Double> expected = new ArrayList<Double>(Collections.nCopies(i < 40 ? 16 : 0, 9.0));
                if (i == rare) expected.set(0, 7.0);
                assertEquals(expected, rows.get(i));
            }
            assertEquals(31, meter.calls); // 32 个不同位置，其中位置 16 是普通 Double。
            assertFalse(diagnostics.get().cacheStats().containsKey(CacheKind.STANDALONE_POSITION));
        }
    }

    @Test public void sparseZipReusesFourDetachedListsAfterEarlyRepeat() {
        String zip = "zip_concat(slice_by_indices(xs,find_indices(tags,key)),"
                + "slice_by_indices(tags,find_indices(tags,key)))";
        FeatureDagEngine engine = engine(source("xs", "USER", "STRING", "SEQUENCE")
                + source("tags", "USER", "STRING", "SEQUENCE") + source("key", "ITEM", "STRING", "SCALAR")
                + output("out", "STRING", zip, 0));
        for (int start : new int[]{0, 160}) {
            Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
            List<String> xs = new ArrayList<String>();
            for (int i = 0; i < 1000; i++) xs.add("x" + i);
            shared.put("xs", xs);
            shared.put("tags", sparseTags());
            List<String> keys = sparseKeys(start, true);
            List<?> rows = engine.generateColumnarResult(request(shared, "key", keys))
                    .candidateFeatureColumns().get("out");
            xs.clear();
            Map<String, List<?>> seen = new LinkedHashMap<String, List<?>>();
            for (int i = 0; i < 200; i++) {
                List<?> row = (List<?>) rows.get(i);
                String key = keys.get(i);
                if ("miss".equals(key)) {
                    assertTrue(row.isEmpty());
                    continue;
                }
                List<?> first = seen.putIfAbsent(key, row);
                if (first != null) assertSame(first, row);
                int offset = Integer.parseInt(key.substring(1)) * 16;
                assertEquals(16, row.size());
                for (int j = 0; j < 16; j++) assertEquals("x" + (offset + j) + "#" + key, row.get(j));
            }
            assertEquals(4, seen.size());
            assertFalse(diagnostics.get().cacheStats().containsKey(CacheKind.STANDALONE_POSITION));
        }
    }

    @Test public void alternatingZipReusesOnlyIdenticalDetachedProjections() {
        String indices = "find_indices(tags,key)";
        String zip = "zip_concat(slice_by_indices(xs," + indices + "),slice_by_indices(tags," + indices + "))";
        FeatureDagEngine engine = engine(source("xs", "USER", "STRING", "SEQUENCE")
                + source("tags", "USER", "STRING", "SEQUENCE") + source("key", "ITEM", "STRING", "SCALAR")
                + output("out", "STRING", zip, 3));
        List<String> xs = new ArrayList<String>();
        List<String> tags = new ArrayList<String>();
        for (int i = 0; i < 365; i++) {
            tags.add("k" + i / 16);
            xs.add("x" + i);
        }
        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        shared.put("xs", xs);
        shared.put("tags", tags);
        List<String> keys = new ArrayList<String>();
        for (int i = 0; i < 200; i++) keys.add("k" + i % 4);
        for (boolean early : new boolean[]{false, true}) {
            // 只交换两行，使第二个 A 在 B、C、D 出现前触发建表。
            if (early) Collections.swap(keys, 1, 4);
            List<?> rows = engine.generateColumnarResult(request(shared, "key", keys))
                    .candidateFeatureColumns().get("out");
            if (early) {
                xs.clear();
                tags.clear();
            }
            Map<String, List<?>> byKey = new LinkedHashMap<String, List<?>>();
            for (int i = 0; i < 200; i++) {
                List<?> row = (List<?>) rows.get(i);
                String key = keys.get(i);
                List<?> first = byKey.putIfAbsent(key, row);
                if (first != null) assertSame(first, row);
                assertEquals(3, row.size());
                int offset = Integer.parseInt(key.substring(1)) * 16;
                for (int j = 0; j < 3; j++) assertEquals("x" + (offset + j) + "#" + key, row.get(j));
            }
            assertEquals(4, byKey.size());
        }
    }
}
