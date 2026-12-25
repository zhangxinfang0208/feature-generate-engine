package com.example.featuredag.api;

import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.PhysicalNode;
import com.example.featuredag.physical.SequenceViewInputMode;
import com.example.featuredag.runtime.CacheKind;
import com.example.featuredag.runtime.ExecutionDiagnostics;
import com.example.featuredag.runtime.FeatureEvaluationException;
import org.junit.Test;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 视图的元素读取失败应由 calc_delta_seq 按候选隔离，位置复用开关只影响缓存。 */
public class DeltaSequenceViewRecoveryTest {
    private static final class History extends AbstractList<Integer> implements RandomAccess {
        final IllegalStateException failure = new IllegalStateException("unreadable history");

        @Override public int size() { return 3; }

        @Override public Integer get(int index) {
            if (index == 1) throw failure;
            return index + 1;
        }
    }

    private static String model(boolean withDefault) {
        return "{\"feature_set_name\":\"delta\",\"version\":\"1\",\"features\":["
                + "{\"definition_type\":\"BASE\",\"name\":\"xs\",\"entity_scopes\":[\"USER\"],"
                + "\"type\":\"INT\",\"value_shape\":\"SEQUENCE\"},"
                + "{\"definition_type\":\"BASE\",\"name\":\"idx\",\"entity_scopes\":[\"ITEM\"],"
                + "\"type\":\"INT\",\"value_shape\":\"SEQUENCE\"},"
                + "{\"definition_type\":\"DERIVED\",\"name\":\"out\",\"type\":\"DOUBLE\","
                + "\"value_shape\":\"SEQUENCE\"," + (withDefault ? "\"dft\":-9.0," : "")
                + "\"expression\":\"calc_delta_seq(slice_by_indices(xs,idx),10)\"}]}";
    }

    private static InitOptions.Builder options(ExecutionEnvironment environment, boolean reuse) {
        return InitOptions.builder().environment(environment).fusionEnabled(false)
                .standalonePositionReuseEnabled(reuse).propagateMissingInputs(true)
                .targetFeatures(Collections.singleton("out"));
    }

    private static OnlineColumnarGenerateRequest request(History history) {
        // 借用 INT 列使读取发生在算子内。第一个候选读取失败，第二个只访问合法位置。
        return OnlineColumnarGenerateRequest.borrowed("delta",
                Collections.<String, List<?>>singletonMap("xs", history), Arrays.asList("a", "b"),
                Collections.<String, List<?>>singletonMap("idx",
                        Arrays.asList(Arrays.asList(0, 1), Arrays.asList(0, 2))));
    }

    @Test public void offlineSingleAndBatchReadViewsDirectlyWithPositionReuseDisabled() {
        AtomicReference<Object> mode = new AtomicReference<Object>();
        FeatureDagEngine engine = FeatureDagEngine.init(model(false), options(ExecutionEnvironment.OFFLINE, false)
                .runtimeTraceObserver((id, plan, result) -> {
                    for (PhysicalNode node : plan.nodes()) {
                        if ("calc_delta_seq".equals(node.executorConfig().get("operatorName"))) {
                            mode.set(node.executorConfig().get("sequenceViewInputMode"));
                        }
                    }
                }).build());
        Map<String, List<?>> row = new LinkedHashMap<String, List<?>>();
        row.put("xs", Arrays.asList(1, 2, 3));
        row.put("idx", Arrays.asList(2, 0, 2));
        List<Double> expected = Arrays.asList(7.0, 9.0, 7.0);
        assertEquals(expected, engine.generate(new OfflineGenerateRequest("one", row)).featureValues().get("out"));
        assertEquals(SequenceViewInputMode.DIRECT, mode.getAndSet(null));

        Map<String, List<?>> other = new LinkedHashMap<String, List<?>>(row);
        other.put("idx", Collections.singletonList(1));
        List<Map<String, List<?>>> rows = engine.generateBatch(
                new OfflineBatchGenerateRequest("batch", Arrays.asList(row, other))).rows();
        assertEquals(expected, rows.get(0).get("out"));
        assertEquals(Collections.singletonList(8.0), rows.get(1).get("out"));
        assertEquals(SequenceViewInputMode.DIRECT, mode.get());
    }

    @Test public void readFailureOnlyDefaultsTheAffectedCandidateWithEitherReuseSetting() {
        for (boolean reuse : new boolean[]{false, true}) {
            AtomicReference<ExecutionDiagnostics> diagnostics = new AtomicReference<ExecutionDiagnostics>();
            FeatureDagEngine engine = FeatureDagEngine.init(model(true), options(ExecutionEnvironment.ONLINE, reuse)
                    .runtimeObserver(diagnostics::set).build());
            List<?> out = engine.generateColumnarResult(request(new History())).candidateFeatureColumns().get("out");
            assertEquals(Arrays.asList(Collections.singletonList(-9.0), Arrays.asList(9.0, 7.0)), out);
            assertEquals(reuse, diagnostics.get().cacheStats().containsKey(CacheKind.STANDALONE_POSITION));
        }
    }

    @Test public void withoutDefaultReadFailureKeepsCandidateIndexAndOriginalCause() {
        for (boolean reuse : new boolean[]{false, true}) {
            History history = new History();
            FeatureDagEngine engine = FeatureDagEngine.init(model(false),
                    options(ExecutionEnvironment.ONLINE, reuse).build());
            FeatureGenerationException error = assertThrows(FeatureGenerationException.class,
                    () -> engine.generateColumnarResult(request(history)));
            assertEquals("out", error.featureName());
            assertTrue(error.getMessage(), error.getMessage().contains("sequence index 1"));
            Throwable cause = error;
            while (cause.getCause() != null && !(cause instanceof FeatureEvaluationException)) {
                cause = cause.getCause();
            }
            assertTrue(cause instanceof FeatureEvaluationException);
            assertEquals("candidate 0", ((FeatureEvaluationException) cause).location());
            while (cause.getCause() != null) cause = cause.getCause();
            assertSame(history.failure, cause);
        }
    }
}
