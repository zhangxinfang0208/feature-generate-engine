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
