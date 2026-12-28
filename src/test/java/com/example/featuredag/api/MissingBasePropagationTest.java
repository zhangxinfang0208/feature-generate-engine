package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.builtin.AbstractBuiltinOperator;
import com.example.featuredag.operator.builtin.FindIndicesOperator;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class MissingBasePropagationTest {
    private static final String CONFIG = "{\"feature_set_name\":\"missing-input-tests\",\"version\":\"1\",\"features\":[\n"
            + "  {\"definition_type\":\"BASE\",\"name\":\"seq\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"],\"dft\":\"missing\"},\n"
            + "  {\"definition_type\":\"BASE\",\"name\":\"app\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"],\"dft\":\"missing\"},\n"
            + "  {\"definition_type\":\"DERIVED\",\"name\":\"idx\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"find_indices(seq, app)\",\"dft\":-9},\n"
            + "  {\"definition_type\":\"DERIVED\",\"name\":\"named\",\"type\":\"INT\",\"expression\":\"min(get_seq_length(idx),1)\",\"dft\":-1},\n"
            + "  {\"definition_type\":\"DERIVED\",\"name\":\"inline\",\"type\":\"INT\",\"expression\":\"min(get_seq_length(find_indices(seq,app)),1)\",\"dft\":-2}\n"
            + "]}\n";

    private static FeatureDagEngine engine(ExecutionEnvironment env, String config) {
        return FeatureDagEngine.init(config, InitOptions.builder().environment(env)
                .propagateMissingInputs(true).build());
    }

    private static void check(Map<String, List<?>> row, List<?> idx, int named, int inline) {
        assertEquals(idx, row.get("idx"));
        assertEquals(Jdk8Compat.listOf(named), row.get("named"));
        assertEquals(Jdk8Compat.listOf(inline), row.get("inline"));
    }

    @Test public void offlineSingleAndBatchKeepEmptyAndPropagateAcrossNamedOutput() {
        FeatureDagEngine engine = engine(ExecutionEnvironment.OFFLINE, CONFIG);
        List<Map<String, List<?>>> rows = Jdk8Compat.<Map<String, List<?>>>listOf(
                Jdk8Compat.<String, List<?>>mapOf("seq", Jdk8Compat.listOf("A"), "app", Jdk8Compat.listOf("A")),
                Jdk8Compat.<String, List<?>>mapOf("seq", Jdk8Compat.listOf("A"), "app", Jdk8Compat.listOf("B")),
                Jdk8Compat.<String, List<?>>mapOf("seq", Jdk8Compat.<Object>listOf(), "app", Jdk8Compat.listOf("B")),
                Jdk8Compat.<String, List<?>>mapOf("seq", Jdk8Compat.listOf("A")),
                Jdk8Compat.<String, List<?>>mapOf("app", Jdk8Compat.listOf("A")),
                Jdk8Compat.<String, List<?>>mapOf());
        List<Map<String, List<?>>> batch = engine.generateBatch(new OfflineBatchGenerateRequest("batch", rows)).rows();
        for (int i = 0; i < rows.size(); i++) {
            assertEquals(batch.get(i), engine.generate(new OfflineGenerateRequest("row", rows.get(i))).featureValues());
        }
        check(batch.get(0), Jdk8Compat.listOf(0), 1, 1);
        check(batch.get(1), Jdk8Compat.<Object>listOf(), 0, 0);
        check(batch.get(2), Jdk8Compat.<Object>listOf(), 0, 0);
        for (int i = 3; i < rows.size(); i++) check(batch.get(i), Jdk8Compat.listOf(-9), -1, -2);
    }

    @Test public void onlineGroupedBroadcastKeepsCandidateOrderAndGroupBoundaries() {
        FeatureDagEngine engine = engine(ExecutionEnvironment.ONLINE, CONFIG);
        List<Map<String, List<?>>> candidates = Jdk8Compat.<Map<String, List<?>>>listOf(
                Jdk8Compat.<String, List<?>>mapOf("app", Jdk8Compat.listOf("A")),
                Jdk8Compat.<String, List<?>>mapOf(),
                Jdk8Compat.<String, List<?>>mapOf("app", Jdk8Compat.listOf("C")));
        List<OnlineRequestGroup> groups = Jdk8Compat.listOf(
                new OnlineRequestGroup("a", Jdk8Compat.<String, List<?>>mapOf("seq", Jdk8Compat.listOf("A")), candidates),
                new OnlineRequestGroup("empty-group", Jdk8Compat.<String, List<?>>mapOf(), Jdk8Compat.<Map<String, List<?>>>listOf()),
                new OnlineRequestGroup("b", Jdk8Compat.<String, List<?>>mapOf(), candidates),
                new OnlineRequestGroup("c", Jdk8Compat.<String, List<?>>mapOf("seq", Jdk8Compat.<Object>listOf()), candidates));
        List<GenerateResult> batch = engine.generateBatch(new OnlineBatchGenerateRequest("batch", groups)).groupResults();
        for (int i = 0; i < groups.size(); i++) {
            OnlineRequestGroup group = groups.get(i);
            GenerateResult single = engine.generate(
                    new OnlineGenerateRequest("single", group.sharedValues(), group.candidates()));
            assertEquals(single.candidateFeatureValues(), batch.get(i).candidateFeatureValues());
        }
        List<Map<String, List<?>>> a = batch.get(0).candidateFeatureValues();
        check(a.get(0), Jdk8Compat.listOf(0), 1, 1);
        check(a.get(1), Jdk8Compat.listOf(-9), -1, -2);
        check(a.get(2), Jdk8Compat.<Object>listOf(), 0, 0);
        assertTrue(batch.get(1).candidateFeatureValues().isEmpty());
        for (Map<String, List<?>> row : batch.get(2).candidateFeatureValues()) {
            check(row, Jdk8Compat.listOf(-9), -1, -2);
        }
        check(batch.get(3).candidateFeatureValues().get(0), Jdk8Compat.<Object>listOf(), 0, 0);
    }

    @Test public void onlyHealthyRowsInvokeTheKernel() {
        AtomicInteger calls = new AtomicInteger();
        AbstractBuiltinOperator counting = new AbstractBuiltinOperator("counted_find", 2, 2, true, false) {
            private final FindIndicesOperator find = new FindIndicesOperator();
            @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
                return find.infer(inputs);
            }
            @Override public Object evaluate(List<Object> args) {
                calls.incrementAndGet();
                return find.evaluate(args);
            }
        };
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG.replace("find_indices", "counted_find"),
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                        .addOperatorExtension(counting).propagateMissingInputs(true).build());
        List<Map<String, List<?>>> candidates = Jdk8Compat.<Map<String, List<?>>>listOf(
                Jdk8Compat.<String, List<?>>mapOf("app", Jdk8Compat.listOf("A")),
                Jdk8Compat.<String, List<?>>mapOf(),
                Jdk8Compat.<String, List<?>>mapOf("app", Jdk8Compat.listOf("Z")));
        engine.generate(new OnlineGenerateRequest("all-missing", Jdk8Compat.<String, List<?>>mapOf(), candidates));
        assertEquals(0, calls.get());
        engine.generate(new OnlineGenerateRequest(
                "mixed", Jdk8Compat.<String, List<?>>mapOf("seq", Jdk8Compat.listOf("A")), candidates));
        assertEquals(2, calls.get());
    }

    @Test public void emptyOutputWithLengthLimitRemainsEmpty() {
        FeatureDagEngine engine = engine(
                ExecutionEnvironment.OFFLINE, CONFIG.replace("\"dft\":-9", "\"dft\":-9,\"seq_max_length\":4"));
        Map<String, List<?>> row = Jdk8Compat.<String, List<?>>mapOf(
                "seq", Jdk8Compat.<Object>listOf(), "app", Jdk8Compat.listOf("A"));
        check(engine.generate(new OfflineGenerateRequest("empty", row)).featureValues(),
                Jdk8Compat.<Object>listOf(), 0, 0);
    }

    @Test public void columnarMissingInputsKeepCandidatePositionsAndSequenceLengthLimit() {
        FeatureDagEngine engine = engine(ExecutionEnvironment.ONLINE,
                CONFIG.replace("\"dft\":-9", "\"dft\":-9,\"seq_max_length\":2"));
        Map<String, List<?>> shared = Jdk8Compat.<String, List<?>>mapOf(
                "seq", Jdk8Compat.listOf("A", "A", "A", "B"));
        List<String> ids = Jdk8Compat.listOf("a", "b", "c", "d");
        OnlineColumnarGenerateRequest request = OnlineColumnarGenerateRequest.borrowed("mixed", shared, ids,
                Jdk8Compat.<String, List<?>>mapOf("app", java.util.Arrays.asList("A", null, "B", "Z")));
        Map<String, List<?>> mixed = engine.generateColumnarResult(request).candidateFeatureColumns();
        assertEquals(
                Jdk8Compat.<List<?>>listOf(
                        Jdk8Compat.listOf(0, 1),
                        Jdk8Compat.listOf(-9),
                        Jdk8Compat.listOf(3),
                        Jdk8Compat.<Integer>listOf()),
                mixed.get("idx"));
        assertEquals(Jdk8Compat.listOf(1, -1, 1, 0), mixed.get("named"));
        List<Map<String, List<?>>> rows = engine.generateColumnar(request).candidateFeatureValues();
        for (int i = 0; i < ids.size(); i++) {
            assertEquals(rows.get(i).get("idx"), mixed.get("idx").get(i));
        }
        OnlineColumnarGenerateResult absent = engine.generateColumnarResult(OnlineColumnarGenerateRequest.borrowed(
                "absent", shared, ids, Jdk8Compat.<String, List<?>>mapOf()));
        assertEquals(Jdk8Compat.listOf(-1, -1, -1, -1), absent.candidateFeatureColumns().get("named"));
        OnlineColumnarGenerateResult empty = engine.generateColumnarResult(OnlineColumnarGenerateRequest.borrowed(
                "empty", shared, Jdk8Compat.<String>listOf(), Jdk8Compat.<String, List<?>>mapOf()));
        assertEquals(Jdk8Compat.<Object>listOf(), empty.candidateFeatureColumns().get("idx"));
    }

    @Test public void missingMayCrossInternalWithoutDefaultButRequestedOutputNeedsOne() {
        String noIdxDefault = CONFIG.replace(",\"dft\":-9", "");
        FeatureDagEngine internal = engine(ExecutionEnvironment.OFFLINE,
                noIdxDefault.replace("\"name\":\"idx\"", "\"name\":\"idx\",\"output_policy\":\"INTERNAL_ONLY\""));
        assertEquals(Jdk8Compat.listOf(-1),
                internal.generate(new OfflineGenerateRequest("row", Jdk8Compat.<String, List<?>>mapOf()))
                        .featureValues().get("named"));
        FeatureDagEngine root = engine(ExecutionEnvironment.OFFLINE, noIdxDefault);
        FeatureGenerationException failure = assertThrows(FeatureGenerationException.class,
                () -> root.generate(new OfflineGenerateRequest("row", Jdk8Compat.<String, List<?>>mapOf())));
        assertTrue(failure.getMessage(), failure.getMessage().contains("idx"));
    }
}
