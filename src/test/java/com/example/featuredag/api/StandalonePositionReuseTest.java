package com.example.featuredag.api;

import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.CacheKind;
import com.example.featuredag.runtime.CacheStats;
import com.example.featuredag.runtime.ExecutionDiagnostics;
import com.example.featuredag.runtime.NodeExecutionSnapshot;
import com.example.featuredag.runtime.RuntimeTracePrinter;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class StandalonePositionReuseTest {
    private static final String MODEL = "{\"feature_set_name\":\"standalone\",\"version\":\"1\",\"features\":["
            + "{\"definition_type\":\"BASE\",\"name\":\"xs\",\"entity_scopes\":[\"USER\"],"
            + "\"type\":\"BIGINT\",\"value_shape\":\"SEQUENCE\"},"
            + "{\"definition_type\":\"BASE\",\"name\":\"idx\",\"entity_scopes\":[\"ITEM\"],"
            + "\"type\":\"INT\",\"value_shape\":\"SEQUENCE\"},"
            + "{\"definition_type\":\"DERIVED\",\"name\":\"out\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\","
            + "\"dft\":-9,\"expression\":\"discrete(max(10,min(slice_by_indices(xs,idx),80)),[10,20,60])\"}]}";

    private static FeatureDagEngine engine(boolean fusion) {
        return FeatureDagEngine.init(MODEL, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .standalonePositionReuseEnabled(true).fusionEnabled(fusion)
                .propagateMissingInputs(true).targetFeatures(Collections.singleton("out")).build());
    }

    private static OnlineColumnarGenerateRequest input(long last) {
        Map<String,List<?>> shared = Collections.<String,List<?>>singletonMap("xs", Arrays.asList(5L, 31L, last));
        Map<String,List<?>> columns = Collections.<String,List<?>>singletonMap("idx", Arrays.asList(
                Arrays.asList(2, 0, 2), null, Arrays.asList(1, 3), Arrays.asList(1, 2, 0),
                Collections.emptyList(), Arrays.asList(2, 1, 2)));
        return OnlineColumnarGenerateRequest.borrowed("same", shared, Arrays.asList("a","b","c","d","e","f"), columns);
    }

    private static void check(FeatureDagEngine engine, long last, int bucket) {
        List<?> output = engine.generateColumnarResult(input(last)).candidateFeatureColumns().get("out");
        assertEquals(Arrays.asList(Arrays.asList(bucket, 1, bucket), Collections.singletonList(-9),
                Collections.singletonList(-9), Arrays.asList(2, bucket, 1),
                Collections.emptyList(), Arrays.asList(bucket, 2, bucket)), output);
    }

    @Test public void sameRowsAndDefaultsWithAndWithoutFusion() {
        for (boolean fusion : new boolean[]{false, true}) {
            FeatureDagEngine engine = engine(fusion);
            assertEquals(fusion, engine.describePhysicalPlan().contains("rewriteRuleId=sequence-element-wise"));
            check(engine, 100L, 3);
            check(engine, 15L, 1);
        }
    }

    @Test public void concurrentCallsDoNotShareValuesOnTheSameEngine() throws Exception {
        final FeatureDagEngine engine = engine(false);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Void> first = () -> {
                for (int i = 0; i < 30; i++) check(engine, 100L, 3);
                return null;
            };
            Callable<Void> second = () -> {
                for (int i = 0; i < 30; i++) check(engine, 15L, 1);
                return null;
            };
            for (Future<Void> task : pool.invokeAll(Arrays.asList(first, second))) task.get();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void positionSwitchIsIndependentOfFusionAndReportsActualHits() {
        assertFalse(InitOptions.online("default").standalonePositionReuseEnabled());
        for (boolean fusion : new boolean[]{false, true}) {
            for (boolean enabled : new boolean[]{false, true}) {
                AtomicReference<ExecutionDiagnostics> captured = new AtomicReference<ExecutionDiagnostics>();
                AtomicReference<String> trace = new AtomicReference<String>();
                FeatureDagEngine engine = FeatureDagEngine.init(MODEL, InitOptions.builder()
                        .environment(ExecutionEnvironment.ONLINE).propagateMissingInputs(true)
                        .standalonePositionReuseEnabled(enabled).fusionEnabled(fusion)
                        .runtimeObserver(captured::set)
                        .runtimeTraceObserver((id, plan, result) -> trace.set(RuntimeTracePrinter.print(id, plan, result)))
                        .build());
                check(engine, 100L, 3);
                ExecutionDiagnostics diagnostics = captured.get();
                assertNotNull(diagnostics);
                assertEquals(fusion, engine.describePhysicalPlan().contains("rewriteRuleId=sequence-element-wise"));
                CacheKind kind = CacheKind.STANDALONE_POSITION;
                if (fusion || !enabled) {
                    assertFalse(diagnostics.cacheStats().containsKey(kind));
                    assertFalse(trace.get().contains("standalonePositions="));
                } else {
                    int nodes = 0;
                    for (NodeExecutionSnapshot node : diagnostics.nodes()) {
                        CacheStats stats = node.cacheStats().get(kind);
                        if (stats == null) continue;
                        nodes++;
                        assertEquals(9, node.inputCount());
                        assertEquals(3, node.uniqueInputCount());
                        assertEquals(6, stats.hits());
                        assertEquals(1, stats.puts());
                    }
                    assertEquals(3, nodes);
                    assertEquals(18, diagnostics.cacheStats().get(kind).hits());
                    assertEquals(3, diagnostics.cacheStats().get(kind).puts());
                    assertTrue(trace.get(), trace.get().contains(
                            "standalonePositions=9 standaloneComputed=3 standaloneTables=1"));
                }
            }
        }
    }
}
