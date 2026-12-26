package com.example.featuredag.api;

import com.example.featuredag.physical.ExecutionEnvironment;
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

/** 通过公共入口验证时间差短表替换后的整行复用。 */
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
}
