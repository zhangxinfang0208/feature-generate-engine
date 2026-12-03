package com.example.featuredag.api;

import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.RuntimeTracePrinter;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class RecoverableFailureTraceTest {
    private static final String CONFIG = """
            {"feature_set_name":"failure-trace","version":"1","features":[
              {"name":"a","type":"DOUBLE","entity_scopes":["ITEM"]},
              {"name":"b","type":"DOUBLE","entity_scopes":["ITEM"]},
              {"name":"total","type":"DOUBLE","definition_type":"DERIVED",
               "expression":"add(add(a, 1), b)","entity_scopes":["ITEM"],"dft":-1,
               "value_shape":"SCALAR","output_policy":"OUTPUT"}]}
            """;

    @Test
    public void reportsFirstLocalFailureAtOriginalCandidateAndPreservesDefaults() {
        AtomicReference<String> trace = new AtomicReference<>();
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).planId("failure-trace")
                .runtimeTraceObserver((id, plan, result) -> trace.set(RuntimeTracePrinter.print(id, plan, result, 64)))
                .build());
        List<Map<String, List<?>>> candidates = List.of(
                Map.of("a", List.of("bad-a"), "b", List.of(1.0)),
                Map.of("a", List.of(2.0), "b", List.of("bad-b\nline")),
                Map.of("a", List.of(3.0), "b", List.of("later")),
                Map.of("a", List.of(4.0), "b", List.of(5.0)));
        GenerateResult output = engine.generate(new OnlineGenerateRequest("test", Map.of(), candidates));

        assertEquals(List.of(List.of(-1.0), List.of(-1.0), List.of(-1.0), List.of(10.0)),
                output.candidateFeatureValues().stream().map(row -> row.get("total")).toList());
        List<String> failures = trace.get().lines().filter(line -> line.contains("operatorFailureCount=")).toList();
        assertEquals(2, failures.size());
        assertTrue(failures.get(0), failures.get(0).contains("operatorFailureCount=1 firstFailureLocation=candidate 0"));
        assertTrue(failures.get(0), failures.get(0).contains("java.lang.IllegalArgumentException: Expected numeric value, got: bad-a"));
        assertTrue(failures.get(1), failures.get(1).contains("operatorFailureCount=2 firstFailureLocation=candidate 1"));
        assertTrue(failures.get(1), failures.get(1).endsWith("bad-b line"));
        assertFalse(failures.get(1).contains("later"));
    }

    @Test
    public void limitsScalarFailureMessageInValueTrace() {
        AtomicReference<String> trace = new AtomicReference<>();
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG.replace("ITEM", "USER"), InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).planId("scalar-trace")
                .runtimeTraceObserver((id, plan, result) -> trace.set(RuntimeTracePrinter.print(id, plan, result, 8)))
                .build());
        GenerateResult output = engine.generate(new OnlineGenerateRequest("scalar",
                Map.of("a", List.of("bad"), "b", List.of(1.0)), List.of(Map.of())));

        assertEquals(List.of(-1.0), output.featureValues().get("total"));
        List<String> failures = trace.get().lines().filter(line -> line.contains("operatorFailureCount=")).toList();
        assertEquals(1, failures.size());
        assertTrue(failures.getFirst(), failures.getFirst().contains("cause=java.lang.IllegalArgumentException: Expected...<truncated,"));
    }
}
