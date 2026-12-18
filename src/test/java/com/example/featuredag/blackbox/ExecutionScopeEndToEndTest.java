package com.example.featuredag.blackbox;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineBatchGenerateRequest;
import com.example.featuredag.api.OnlineColumnarGenerateRequest;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.api.OnlineRequestGroup;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.RecoverableBatchOperatorKernel;
import com.example.featuredag.operator.builtin.AbstractBuiltinOperator;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.util.Collections.*;
import static org.junit.Assert.*;

/** 每个测试独占引擎和计数器。直接在算子入口计数，区分派发次数与实际传入行数。 */
public class ExecutionScopeEndToEndTest {
    private final Probe user = new Probe("probe_user");
    private final Probe scene = new Probe("probe_scene");
    private final Probe item = new Probe("probe_item");
    private final EndToEndTrace trace = new EndToEndTrace();

    private static final class Probe extends AbstractBuiltinOperator implements RecoverableBatchOperatorKernel {
        private int singles;
        private int batches;
        private int rows;

        Probe(String name) { super(name, 1, 1, true, true); }

        @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
            OperatorInputMetadata input = inputs.get(0);
            return new OperatorInference(input.outputType(), input.entityScopes(), input.valueShape());
        }

        @Override public Object evaluate(List<Object> arguments) {
            singles++;
            return arguments.get(0);
        }

        @Override public BatchOperatorResult evaluateBatch(BatchOperatorCall call) {
            batches++;
            rows += call.rowCount();
            return new BatchOperatorResult(call.arguments().get(0));
        }

        void assertCalls(int expectedSingles, int expectedBatches, int expectedRows) {
            assertEquals(name() + " Single", expectedSingles, singles);
            assertEquals(name() + " Batch", expectedBatches, batches);
            assertEquals(name() + " Batch rows", expectedRows, rows);
        }
    }

    private FeatureDagEngine engine() {
        return FeatureDagEngine.init(EndToEndCases.DATA.resolve("scope-model-feature-set.json"),
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                        .propagateMissingInputs(true).runtimeTraceObserver(trace)
                        .addOperatorExtension(user).addOperatorExtension(scene).addOperatorExtension(item).build());
    }

    private static Map<String, List<?>> shared(String user, String slot) {
        Map<String, List<?>> values = new LinkedHashMap<>();
        values.put("user_key", singletonList(user));
        values.put("slot_key", singletonList(slot));
        return values;
    }

    private static Map<String, List<?>> tags(String tag) {
        return singletonMap("tags", singletonList(tag));
    }

    private static Map<String, List<?>> label(String value) {
        return singletonMap("label", singletonList(value));
    }

    @Test public void sharedNodesRunOnceForAllCandidatesInOneRequest() {
        GenerateResult result = engine().generate(new OnlineGenerateRequest(
                "one", shared("u", "s"), nCopies(512, tags("A"))));
        assertEquals(nCopies(512, label("u#s#a")), result.candidateFeatureValues());
        user.assertCalls(1, 0, 0);
        scene.assertCalls(1, 0, 0);
        item.assertCalls(0, 1, 512);
    }

    @Test public void columnarRequestsKeepSharedNodesOutsideTheCandidateDomain() {
        OnlineColumnarGenerateRequest columns = new OnlineColumnarGenerateRequest(
                "column", shared("u", "s"), nCopies(512, "same"),
                singletonMap("tags", nCopies(512, singletonList("B"))));
        assertEquals(nCopies(512, "u#s#b"), engine().generateColumnarResult(columns)
                .candidateFeatureColumns().get("label"));
        user.assertCalls(1, 0, 0);
        scene.assertCalls(1, 0, 0);
        item.assertCalls(0, 1, 512);
    }

    @Test public void groupedBatchComputesOneSharedRowPerGroup() {
        List<OnlineRequestGroup> groups = Arrays.asList(
                new OnlineRequestGroup("a", shared("u1", "s1"), nCopies(365, tags("A"))),
                new OnlineRequestGroup("b", shared("u2", "s2"), nCopies(147, tags("B"))));
        List<GenerateResult> results = engine().generateBatch(new OnlineBatchGenerateRequest("two", groups))
                .groupResults();
        assertEquals(2, results.size());
        assertEquals(nCopies(365, label("u1#s1#a")), results.get(0).candidateFeatureValues());
        assertEquals(nCopies(147, label("u2#s2#b")), results.get(1).candidateFeatureValues());
        user.assertCalls(0, 1, 2);
        scene.assertCalls(0, 1, 2);
        item.assertCalls(0, 1, 512);
    }

    @Test public void inheritedFailuresAndMissingRowsNeverCountAsCoverage() {
        List<Map<String, List<?>>> rows = Arrays.asList(singletonMap("tags", emptyList()), emptyMap());
        GenerateResult result = engine().generate(new OnlineGenerateRequest("skip", shared("u", "s"), rows));
        assertEquals(nCopies(2, label("missing")), result.candidateFeatureValues());
        item.assertCalls(0, 0, 0);
        assertTrue(trace.single.contains("probe_user"));
        assertTrue(trace.batch.toString(), trace.batch.isEmpty());
    }

    @Test public void onlyHealthyRowsReachTheDownstreamKernel() {
        List<Map<String, List<?>>> rows = Arrays.asList(
                tags("A"), singletonMap("tags", emptyList()), emptyMap(), tags("B"));
        GenerateResult result = engine().generate(new OnlineGenerateRequest("mixed", shared("u", "s"), rows));
        assertEquals(Arrays.asList(label("u#s#a"), label("missing"), label("missing"), label("u#s#b")),
                result.candidateFeatureValues());
        item.assertCalls(0, 1, 2);
        assertTrue(trace.batch.containsKey("lower"));
        assertTrue(trace.batch.containsKey("probe_item"));
    }
}
