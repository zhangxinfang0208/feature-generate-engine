package com.example.featuredag.api;

import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.ExecutionDiagnostics;
import com.example.featuredag.runtime.FeatureEvaluationException;
import com.example.featuredag.runtime.InMemoryRuntimeObserver;
import com.example.featuredag.runtime.NodeExecutionSnapshot;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 验证请求级或常量 FailedValueHandle 传入批/候选域时保留执行域、回退计数和失败边界。 */
public class FailedValueHandleDomainPreservationTest {
    private static final String SCALAR_WITH_DFT =
            "{\"feature_set_name\":\"domain\",\"version\":\"1\",\"features\":["
            + "{\"name\":\"u\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"ITEM\"]},"
            + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\",\"dft\":-1,"
            + "\"expression\":\"add(log_base(u,2,16),x)\"}"
            + "]}";

    private static final String SCALAR_NO_DFT =
            "{\"feature_set_name\":\"domain\",\"version\":\"1\",\"features\":["
            + "{\"name\":\"u\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"ITEM\"]},"
            + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\","
            + "\"expression\":\"add(log_base(u,2,16),x)\"}"
            + "]}";

    private static final String SEQUENCE_WITH_DFT =
            "{\"feature_set_name\":\"domain_seq\",\"version\":\"1\",\"features\":["
            + "{\"name\":\"u\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"xs\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},"
            + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\",\"value_shape\":\"SEQUENCE\",\"dft\":-1,"
            + "\"expression\":\"add(log_base(u,2,16),xs)\"}"
            + "]}";

    private static final String OFFLINE_CONST_FAIL_WITH_DFT =
            "{\"feature_set_name\":\"offline_const\",\"version\":\"1\",\"features\":["
            + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\",\"dft\":-1,"
            + "\"expression\":\"add(log_base(0,2,16),x)\"}"
            + "]}";

    private static final String OFFLINE_CONST_FAIL_NO_DFT =
            "{\"feature_set_name\":\"offline_const\",\"version\":\"1\",\"features\":["
            + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\","
            + "\"expression\":\"add(log_base(0,2,16),x)\"}"
            + "]}";

    @Test
    public void sharedFailurePreservesCandidateDomainAcrossAllOnlineEntries() {
        Map<String, List<?>> shared = Collections.<String, List<?>>singletonMap("u", Collections.singletonList(0.0));
        List<Map<String, List<?>>> candidates = Arrays.asList(
                Collections.<String, List<?>>singletonMap("x", Collections.singletonList(10.0)),
                Collections.<String, List<?>>singletonMap("x", Collections.singletonList(20.0)),
                Collections.<String, List<?>>singletonMap("x", Collections.singletonList(30.0)));
        List<String> ids = Arrays.asList("c0", "c1", "c2");
        Map<String, List<?>> columns = Collections.<String, List<?>>singletonMap("x", Arrays.asList(10.0, 20.0, 30.0));
        List<Map<String, List<?>>> expectedRows = Arrays.asList(
                Collections.<String, List<?>>singletonMap("out", Collections.singletonList(-1.0)),
                Collections.<String, List<?>>singletonMap("out", Collections.singletonList(-1.0)),
                Collections.<String, List<?>>singletonMap("out", Collections.singletonList(-1.0)));

        for (boolean propagate : new boolean[] {false, true}) {
            InMemoryRuntimeObserver observer = new InMemoryRuntimeObserver(16);
            FeatureDagEngine engine = FeatureDagEngine.init(SCALAR_WITH_DFT, InitOptions.builder()
                    .environment(ExecutionEnvironment.ONLINE)
                    .propagateMissingInputs(propagate)
                    .runtimeObserver(observer)
                    .build());

            GenerateResult rowResult = engine.generate(new OnlineGenerateRequest("req-row", shared, candidates));
            assertTrue(rowResult.featureValues().isEmpty());
            assertEquals(expectedRows, rowResult.candidateFeatureValues());
            assertEquals(3, totalFallbackCount(observer.latest()));

            OnlineColumnarGenerateRequest columnarRequest =
                    new OnlineColumnarGenerateRequest("req-col", shared, ids, columns);
            GenerateResult colRowResult = engine.generateColumnar(columnarRequest);
            assertTrue(colRowResult.featureValues().isEmpty());
            assertEquals(expectedRows, colRowResult.candidateFeatureValues());
            assertEquals(3, totalFallbackCount(observer.latest()));

            OnlineColumnarGenerateResult colResult = engine.generateColumnarResult(columnarRequest);
            assertTrue(colResult.sharedFeatureValues().isEmpty());
            assertEquals(
                    Collections.<String, List<?>>singletonMap("out", Arrays.asList(-1.0, -1.0, -1.0)),
                    colResult.candidateFeatureColumns());
            assertEquals(3, totalFallbackCount(observer.latest()));

            OnlineBatchGenerateResult batchResult = engine.generateBatch(new OnlineBatchGenerateRequest(
                    "req-batch",
                    Collections.singletonList(new OnlineRequestGroup("g0", shared, candidates))));
            assertEquals(1, batchResult.groupResults().size());
            GenerateResult groupResult = batchResult.groupResults().get(0);
            assertTrue(groupResult.featureValues().isEmpty());
            assertEquals(expectedRows, groupResult.candidateFeatureValues());
            assertEquals(3, totalFallbackCount(observer.latest()));
        }
    }

    @Test
    public void emptyCandidatesWithoutDefaultSucceedConsistentlyAcrossOnlineEntries() {
        Map<String, List<?>> shared = Collections.<String, List<?>>singletonMap("u", Collections.singletonList(0.0));
        List<Map<String, List<?>>> emptyCandidates = Collections.emptyList();
        OnlineColumnarGenerateRequest emptyColumnar = new OnlineColumnarGenerateRequest(
                "col-empty",
                shared,
                Collections.<String>emptyList(),
                Collections.<String, List<?>>singletonMap("x", Collections.emptyList()));

        InMemoryRuntimeObserver observer = new InMemoryRuntimeObserver(16);
        FeatureDagEngine engine = FeatureDagEngine.init(SCALAR_NO_DFT, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE)
                .runtimeObserver(observer)
                .build());

        GenerateResult rowResult = engine.generate(new OnlineGenerateRequest("r0", shared, emptyCandidates));
        assertTrue(rowResult.featureValues().isEmpty());
        assertTrue(rowResult.candidateFeatureValues().isEmpty());
        assertEquals(0, totalFallbackCount(observer.latest()));

        GenerateResult colRowResult = engine.generateColumnar(emptyColumnar);
        assertTrue(colRowResult.featureValues().isEmpty());
        assertTrue(colRowResult.candidateFeatureValues().isEmpty());
        assertEquals(0, totalFallbackCount(observer.latest()));

        OnlineColumnarGenerateResult colResult = engine.generateColumnarResult(emptyColumnar);
        assertTrue(colResult.sharedFeatureValues().isEmpty());
        assertEquals(
                Collections.<String, List<?>>singletonMap("out", Collections.emptyList()),
                colResult.candidateFeatureColumns());
        assertEquals(0, totalFallbackCount(observer.latest()));

        GenerateResult batchGroup = engine.generateBatch(new OnlineBatchGenerateRequest(
                "b0",
                Collections.singletonList(new OnlineRequestGroup("g0", shared, emptyCandidates))))
                .groupResults().get(0);
        assertTrue(batchGroup.featureValues().isEmpty());
        assertTrue(batchGroup.candidateFeatureValues().isEmpty());
        assertEquals(0, totalFallbackCount(observer.latest()));

        // 融合路径（SequenceTransformExecutor）在空候选无 dft 时同样不触发共享失败。
        String fusedConfig =
                "{\"feature_set_name\":\"fused_empty\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"a\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"b\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"ts\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"ia\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},"
                + "{\"name\":\"z\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\","
                + "\"expression\":\"zip_concat(slice_by_indices(ia,intersection(find_indices(a,1),find_indices(b,1))),"
                + "slice_by_indices(ts,intersection(find_indices(a,1),find_indices(b,1))))\"}"
                + "]}";
        FeatureDagEngine fused = FeatureDagEngine.init(fusedConfig, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE)
                .fusionEnabled(true)
                .build());
        assertTrue(fused.describePhysicalPlan().contains("rewriteRuleId=sequence-zip"));
        Map<String, List<?>> brokenShared = new LinkedHashMap<String, List<?>>();
        brokenShared.put("a", Arrays.asList(1, 1));
        brokenShared.put("b", Arrays.asList(1, 1));
        brokenShared.put("ts", Collections.singletonList(1));
        GenerateResult fusedRow = fused.generate(new OnlineGenerateRequest("f0", brokenShared, emptyCandidates));
        assertTrue(fusedRow.featureValues().isEmpty());
        assertTrue(fusedRow.candidateFeatureValues().isEmpty());
        OnlineColumnarGenerateResult fusedCol = fused.generateColumnarResult(new OnlineColumnarGenerateRequest(
                "fc0", brokenShared, Collections.<String>emptyList(),
                Collections.<String, List<?>>singletonMap("ia", Collections.emptyList())));
        assertTrue(fusedCol.sharedFeatureValues().isEmpty());
        assertEquals(
                Collections.<String, List<?>>singletonMap("z", Collections.emptyList()),
                fusedCol.candidateFeatureColumns());
    }

    @Test
    public void sequenceOutputAndMixedMissingRowsPreserveCandidateDomainAndFallbacks() {
        Map<String, List<?>> shared = Collections.<String, List<?>>singletonMap("u", Collections.singletonList(0.0));
        List<Map<String, List<?>>> candidates = Arrays.asList(
                Collections.<String, List<?>>singletonMap("xs", Arrays.asList(10.0, 20.0)),
                Collections.<String, List<?>>emptyMap(),
                Collections.<String, List<?>>singletonMap("xs", Collections.singletonList(30.0)));
        List<Object> columnCells = new ArrayList<Object>();
        columnCells.add(Arrays.asList(10.0, 20.0));
        columnCells.add(null);
        columnCells.add(Collections.singletonList(30.0));
        OnlineColumnarGenerateRequest columnarRequest = new OnlineColumnarGenerateRequest(
                "seq-col",
                shared,
                Arrays.asList("c0", "c1", "c2"),
                Collections.<String, List<?>>singletonMap("xs", columnCells));

        List<Double> defaultSeq = Collections.singletonList(-1.0);
        List<Map<String, List<?>>> expectedRows = Arrays.asList(
                Collections.<String, List<?>>singletonMap("out", defaultSeq),
                Collections.<String, List<?>>singletonMap("out", defaultSeq),
                Collections.<String, List<?>>singletonMap("out", defaultSeq));

        InMemoryRuntimeObserver observer = new InMemoryRuntimeObserver(16);
        FeatureDagEngine engine = FeatureDagEngine.init(SEQUENCE_WITH_DFT, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE)
                .propagateMissingInputs(true)
                .runtimeObserver(observer)
                .build());

        GenerateResult rowResult = engine.generate(new OnlineGenerateRequest("seq-row", shared, candidates));
        assertTrue(rowResult.featureValues().isEmpty());
        assertEquals(expectedRows, rowResult.candidateFeatureValues());
        assertEquals(3, totalFallbackCount(observer.latest()));

        GenerateResult colRowResult = engine.generateColumnar(columnarRequest);
        assertTrue(colRowResult.featureValues().isEmpty());
        assertEquals(expectedRows, colRowResult.candidateFeatureValues());
        assertEquals(3, totalFallbackCount(observer.latest()));

        OnlineColumnarGenerateResult colResult = engine.generateColumnarResult(columnarRequest);
        assertTrue(colResult.sharedFeatureValues().isEmpty());
        assertEquals(
                Collections.<String, List<?>>singletonMap("out", Arrays.asList(defaultSeq, defaultSeq, defaultSeq)),
                colResult.candidateFeatureColumns());
        assertEquals(3, totalFallbackCount(observer.latest()));

        GenerateResult batchGroup = engine.generateBatch(new OnlineBatchGenerateRequest(
                "seq-batch",
                Collections.singletonList(new OnlineRequestGroup("g0", shared, candidates))))
                .groupResults().get(0);
        assertTrue(batchGroup.featureValues().isEmpty());
        assertEquals(expectedRows, batchGroup.candidateFeatureValues());
        assertEquals(3, totalFallbackCount(observer.latest()));
    }

    @Test
    public void offlineBatchConstantFailureWithRowDomainPreservesRowFallbacksAndErrors() {
        List<Map<String, List<?>>> rows = Arrays.asList(
                Collections.<String, List<?>>singletonMap("x", Collections.singletonList(10.0)),
                Collections.<String, List<?>>singletonMap("x", Collections.singletonList(20.0)),
                Collections.<String, List<?>>singletonMap("x", Collections.singletonList(30.0)));
        List<Map<String, List<?>>> mixedMissingRows = Arrays.asList(
                Collections.<String, List<?>>singletonMap("x", Collections.singletonList(10.0)),
                Collections.<String, List<?>>emptyMap(),
                Collections.<String, List<?>>singletonMap("x", Collections.singletonList(30.0)));
        List<Map<String, List<?>>> expectedRows = Arrays.asList(
                Collections.<String, List<?>>singletonMap("out", Collections.singletonList(-1.0)),
                Collections.<String, List<?>>singletonMap("out", Collections.singletonList(-1.0)),
                Collections.<String, List<?>>singletonMap("out", Collections.singletonList(-1.0)));

        InMemoryRuntimeObserver observer = new InMemoryRuntimeObserver(16);
        FeatureDagEngine withDft = FeatureDagEngine.init(OFFLINE_CONST_FAIL_WITH_DFT, InitOptions.builder()
                .environment(ExecutionEnvironment.OFFLINE)
                .propagateMissingInputs(true)
                .runtimeObserver(observer)
                .build());

        OfflineBatchGenerateResult fullResult = withDft.generateBatch(
                new OfflineBatchGenerateRequest("off-full", rows));
        assertEquals(expectedRows, fullResult.rows());
        assertEquals(3, totalFallbackCount(observer.latest()));

        OfflineBatchGenerateResult mixedResult = withDft.generateBatch(
                new OfflineBatchGenerateRequest("off-mixed", mixedMissingRows));
        assertEquals(expectedRows, mixedResult.rows());
        assertEquals(3, totalFallbackCount(observer.latest()));

        FeatureDagEngine noDft = FeatureDagEngine.init(OFFLINE_CONST_FAIL_NO_DFT, InitOptions.builder()
                .environment(ExecutionEnvironment.OFFLINE)
                .build());
        OfflineBatchGenerateResult emptyResult = noDft.generateBatch(
                new OfflineBatchGenerateRequest("off-empty", Collections.<Map<String, List<?>>>emptyList()));
        assertTrue(emptyResult.rows().isEmpty());

        try {
            noDft.generateBatch(new OfflineBatchGenerateRequest("off-fail", rows));
            fail("Expected offline batch failure when no dft is configured");
        } catch (FeatureGenerationException error) {
            FeatureEvaluationException boundary = requireCause(error, FeatureEvaluationException.class);
            assertEquals("out", boundary.featureName());
            assertTrue(causeMessages(error), causeMessages(error).contains("log_base"));
        }
    }

    @Test
    public void preservesUpstreamErrorOrderAndNamedFailureBoundaries() {
        // 1. 参数顺序：候选行上的第一个失败参数（first_element）优先于后面的共享失败参数（log_base）。
        String orderConfig =
                "{\"feature_set_name\":\"err_order\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"u\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"item_seq\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},"
                + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\","
                + "\"expression\":\"add(first_element(item_seq),log_base(u,2,16))\"}"
                + "]}";
        FeatureDagEngine orderEngine = FeatureDagEngine.init(orderConfig, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE)
                .build());
        Map<String, List<?>> sharedZero = Collections.<String, List<?>>singletonMap("u", Collections.singletonList(0.0));
        List<Map<String, List<?>>> firstBadArg0 = Arrays.asList(
                Collections.<String, List<?>>singletonMap("item_seq", Collections.emptyList()),
                Collections.<String, List<?>>singletonMap("item_seq", Collections.singletonList(10)));
        assertUpstreamError(orderEngine, sharedZero, firstBadArg0, "out", "first_element");

        List<Map<String, List<?>>> firstBadArg1 = Arrays.asList(
                Collections.<String, List<?>>singletonMap("item_seq", Collections.singletonList(10)),
                Collections.<String, List<?>>singletonMap("item_seq", Collections.emptyList()));
        assertUpstreamError(orderEngine, sharedZero, firstBadArg1, "out", "log_base");

        // 2. 具名共享中间特征无 dft：即使外层有 dft 且零候选，也必须在 mid 边界失败。
        String namedSharedNoDft =
                "{\"feature_set_name\":\"named_shared\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"u\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"ITEM\"]},"
                + "{\"name\":\"mid\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\",\"output_policy\":\"INTERNAL_ONLY\","
                + "\"expression\":\"log_base(u,2,16)\"},"
                + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\",\"dft\":-1,"
                + "\"expression\":\"add(mid,x)\"}"
                + "]}";
        FeatureDagEngine namedSharedEngine = FeatureDagEngine.init(namedSharedNoDft, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE)
                .build());
        assertUpstreamError(namedSharedEngine, sharedZero, Collections.<Map<String, List<?>>>emptyList(), "mid", "log_base");
        assertUpstreamError(namedSharedEngine, sharedZero,
                Collections.singletonList(Collections.<String, List<?>>singletonMap("x", Collections.singletonList(10.0))),
                "mid", "log_base");

        // 3. 具名共享中间特征有 dft：先在 mid 恢复，再参与下游候选计算。
        String namedSharedWithDft =
                "{\"feature_set_name\":\"named_shared_dft\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"u\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"ITEM\"]},"
                + "{\"name\":\"mid\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\",\"output_policy\":\"INTERNAL_ONLY\",\"dft\":5,"
                + "\"expression\":\"log_base(u,2,16)\"},"
                + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\",\"dft\":-1,"
                + "\"expression\":\"add(mid,x)\"}"
                + "]}";
        InMemoryRuntimeObserver observer = new InMemoryRuntimeObserver(8);
        FeatureDagEngine recoveredMidEngine = FeatureDagEngine.init(namedSharedWithDft, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE)
                .runtimeObserver(observer)
                .build());
        OnlineColumnarGenerateResult recovered = recoveredMidEngine.generateColumnarResult(
                new OnlineColumnarGenerateRequest(
                        "mid-ok",
                        sharedZero,
                        Arrays.asList("c0", "c1", "c2"),
                        Collections.<String, List<?>>singletonMap("x", Arrays.asList(10.0, 20.0, 30.0))));
        assertTrue(recovered.sharedFeatureValues().isEmpty());
        assertEquals(
                Collections.<String, List<?>>singletonMap("out", Arrays.asList(15.0, 25.0, 35.0)),
                recovered.candidateFeatureColumns());
        assertEquals(1, totalFallbackCount(observer.latest()));

        // 4. 具名候选域中间特征无 dft：共享失败传到候选中间特征时保留 mid 失败边界。
        String namedCandidateNoDft =
                "{\"feature_set_name\":\"named_cand\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"u\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"ITEM\"]},"
                + "{\"name\":\"mid\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\",\"output_policy\":\"INTERNAL_ONLY\","
                + "\"expression\":\"add(log_base(u,2,16),x)\"},"
                + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\",\"dft\":-1,"
                + "\"expression\":\"add(mid,1)\"}"
                + "]}";
        FeatureDagEngine namedCandEngine = FeatureDagEngine.init(namedCandidateNoDft, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE)
                .build());
        assertUpstreamError(namedCandEngine, sharedZero,
                Arrays.asList(
                        Collections.<String, List<?>>singletonMap("x", Collections.singletonList(10.0)),
                        Collections.<String, List<?>>singletonMap("x", Collections.singletonList(20.0))),
                "mid", "log_base");
    }

    private static void assertUpstreamError(
            FeatureDagEngine engine,
            Map<String, List<?>> shared,
            List<Map<String, List<?>>> candidates,
            String expectedBoundaryFeature,
            String expectedCauseSubstring) {
        try {
            engine.generate(new OnlineGenerateRequest("err-row", shared, candidates));
            fail("Expected generate to fail at " + expectedBoundaryFeature);
        } catch (FeatureGenerationException error) {
            FeatureEvaluationException boundary = requireCause(error, FeatureEvaluationException.class);
            assertEquals(expectedBoundaryFeature, boundary.featureName());
            assertTrue(causeMessages(error), causeMessages(error).contains(expectedCauseSubstring));
        }

        try {
            engine.generateBatch(new OnlineBatchGenerateRequest(
                    "err-batch",
                    Collections.singletonList(new OnlineRequestGroup("g0", shared, candidates))));
            fail("Expected generateBatch to fail at " + expectedBoundaryFeature);
        } catch (FeatureGenerationException error) {
            FeatureEvaluationException boundary = requireCause(error, FeatureEvaluationException.class);
            assertEquals(expectedBoundaryFeature, boundary.featureName());
            assertTrue(causeMessages(error), causeMessages(error).contains(expectedCauseSubstring));
        }
    }

    private static int totalFallbackCount(ExecutionDiagnostics diagnostics) {
        int total = 0;
        for (NodeExecutionSnapshot node : diagnostics.nodes()) {
            total += node.fallbackCount();
        }
        return total;
    }

    private static <T extends Throwable> T requireCause(Throwable error, Class<T> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) return type.cast(current);
            current = current.getCause();
        }
        fail("Expected cause of type " + type.getName() + " in " + error);
        return null;
    }

    private static String causeMessages(Throwable error) {
        StringBuilder builder = new StringBuilder();
        Throwable current = error;
        while (current != null) {
            if (builder.length() > 0) builder.append(" | ");
            builder.append(current.getClass().getSimpleName()).append(": ").append(current.getMessage());
            current = current.getCause();
        }
        return builder.toString();
    }
}
