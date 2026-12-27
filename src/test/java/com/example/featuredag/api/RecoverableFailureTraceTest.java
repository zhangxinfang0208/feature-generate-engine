package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.RuntimeTracePrinter;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class RecoverableFailureTraceTest {
    private static final String CONFIG = ""
            + "{\"feature_set_name\":\"failure-trace\",\"version\":\"1\",\"features\":[\n"
            + "  {\"name\":\"a\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"name\":\"b\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"name\":\"total\",\"type\":\"DOUBLE\",\"definition_type\":\"DERIVED\",\n"
            + "   \"expression\":\"add(add(a, 1), b)\",\"entity_scopes\":[\"ITEM\"],\"dft\":-1,\n"
            + "   \"value_shape\":\"SCALAR\",\"output_policy\":\"OUTPUT\"}]}\n";

    @Test
    public void reportsFirstLocalFailureAtOriginalCandidateAndPreservesDefaults() {
        AtomicReference<String> trace = new AtomicReference<String>();
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).planId("failure-trace")
                .runtimeTraceObserver((id, plan, result) -> trace.set(RuntimeTracePrinter.print(id, plan, result, 64)))
                .build());
        List<Map<String, List<?>>> candidates = Jdk8Compat.<Map<String, List<?>>>listOf(
                Jdk8Compat.<String, List<?>>mapOf("a", Jdk8Compat.listOf("bad-a"), "b", Jdk8Compat.listOf(1.0)),
                Jdk8Compat.<String, List<?>>mapOf("a", Jdk8Compat.listOf(2.0), "b", Jdk8Compat.listOf("bad-b\nline")),
                Jdk8Compat.<String, List<?>>mapOf("a", Jdk8Compat.listOf(3.0), "b", Jdk8Compat.listOf("later")),
                Jdk8Compat.<String, List<?>>mapOf("a", Jdk8Compat.listOf(4.0), "b", Jdk8Compat.listOf(5.0)));
        GenerateResult output = engine.generate(new OnlineGenerateRequest(
                "test", Jdk8Compat.<String, List<?>>mapOf(), candidates));

        assertEquals(Jdk8Compat.<List<Double>>listOf(
                        Jdk8Compat.listOf(-1.0),
                        Jdk8Compat.listOf(-1.0),
                        Jdk8Compat.listOf(-1.0),
                        Jdk8Compat.listOf(10.0)),
                Jdk8Compat.<List<?>>toList(output.candidateFeatureValues().stream().<List<?>>map(row -> row.get("total"))));
        List<String> failures = Jdk8Compat.<String>toList(
                Arrays.stream(trace.get().split("\\R")).filter(line -> line.contains("operatorFailureCount=")));
        assertEquals(2, failures.size());
        assertTrue(failures.get(0), failures.get(0).contains("operatorFailureCount=1 firstFailureLocation=candidate 0"));
        assertTrue(failures.get(0), failures.get(0).contains("java.lang.IllegalArgumentException: Expected numeric value, got: bad-a"));
        assertTrue(failures.get(1), failures.get(1).contains("operatorFailureCount=2 firstFailureLocation=candidate 1"));
        assertTrue(failures.get(1), failures.get(1).endsWith("bad-b line"));
        assertFalse(failures.get(1).contains("later"));
    }

    @Test
    public void limitsScalarFailureMessageInValueTrace() {
        AtomicReference<String> trace = new AtomicReference<String>();
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG.replace("ITEM", "USER"), InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).planId("scalar-trace")
                .runtimeTraceObserver((id, plan, result) -> trace.set(RuntimeTracePrinter.print(id, plan, result, 8)))
                .build());
        GenerateResult output = engine.generate(new OnlineGenerateRequest("scalar",
                Jdk8Compat.<String, List<?>>mapOf("a", Jdk8Compat.listOf("bad"), "b", Jdk8Compat.listOf(1.0)),
                Jdk8Compat.<Map<String, List<?>>>listOf(Jdk8Compat.<String, List<?>>mapOf())));

        assertEquals(Jdk8Compat.listOf(-1.0), output.featureValues().get("total"));
        List<String> failures = Jdk8Compat.<String>toList(
                Arrays.stream(trace.get().split("\\R")).filter(line -> line.contains("operatorFailureCount=")));
        assertEquals(1, failures.size());
        assertTrue(Jdk8Compat.first(failures),
                Jdk8Compat.first(failures).contains("cause=java.lang.IllegalArgumentException: Expected...<truncated,"));
    }
}
