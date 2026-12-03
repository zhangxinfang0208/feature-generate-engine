package com.example.featuredag.api;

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
    private static final String CONFIG = """
            {"feature_set_name":"missing-input-tests","version":"1","features":[
              {"definition_type":"BASE","name":"seq","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"],"dft":"missing"},
              {"definition_type":"BASE","name":"app","type":"STRING","entity_scopes":["ITEM"],"dft":"missing"},
              {"definition_type":"DERIVED","name":"idx","type":"INT","value_shape":"SEQUENCE","expression":"find_indices(seq, app)","dft":-9},
              {"definition_type":"DERIVED","name":"named","type":"INT","expression":"min(get_seq_length(idx),1)","dft":-1},
              {"definition_type":"DERIVED","name":"inline","type":"INT","expression":"min(get_seq_length(find_indices(seq,app)),1)","dft":-2}
            ]}
            """;

    private static FeatureDagEngine engine(ExecutionEnvironment env, String config) {
        return FeatureDagEngine.init(config, InitOptions.builder().environment(env)
                .propagateMissingInputs(true).build());
    }

    private static void check(Map<String,List<?>> row, List<?> idx, int named, int inline) {
        assertEquals(idx, row.get("idx"));
        assertEquals(List.of(named), row.get("named"));
        assertEquals(List.of(inline), row.get("inline"));
    }

    @Test public void offlineSingleAndBatchKeepEmptyAndPropagateAcrossNamedOutput() {
        FeatureDagEngine engine = engine(ExecutionEnvironment.OFFLINE, CONFIG);
        List<Map<String,List<?>>> rows = List.of(
                Map.of("seq",List.of("A"),"app",List.of("A")),
                Map.of("seq",List.of("A"),"app",List.of("B")),
                Map.of("seq",List.of(),"app",List.of("B")),
                Map.of("seq",List.of("A")), Map.of("app",List.of("A")), Map.of());
        var batch = engine.generateBatch(new OfflineBatchGenerateRequest("batch", rows)).rows();
        for (int i = 0; i < rows.size(); i++) {
            assertEquals(batch.get(i), engine.generate(new OfflineGenerateRequest("row", rows.get(i))).featureValues());
        }
        check(batch.get(0), List.of(0), 1, 1);
        check(batch.get(1), List.of(), 0, 0);
        check(batch.get(2), List.of(), 0, 0);
        for (int i = 3; i < rows.size(); i++) check(batch.get(i), List.of(-9), -1, -2);
    }

    @Test public void onlineGroupedBroadcastKeepsCandidateOrderAndGroupBoundaries() {
        FeatureDagEngine engine = engine(ExecutionEnvironment.ONLINE, CONFIG);
        List<Map<String,List<?>>> candidates = List.of(Map.of("app",List.of("A")), Map.of(), Map.of("app",List.of("C")));
        List<OnlineRequestGroup> groups = List.of(
                new OnlineRequestGroup("a", Map.of("seq", List.of("A")), candidates),
                new OnlineRequestGroup("empty-group", Map.of(), List.of()),
                new OnlineRequestGroup("b", Map.of(), candidates),
                new OnlineRequestGroup("c", Map.of("seq", List.of()), candidates));
        var batch = engine.generateBatch(new OnlineBatchGenerateRequest("batch", groups)).groupResults();
        for (int i = 0; i < groups.size(); i++) {
            var group = groups.get(i);
            var single = engine.generate(new OnlineGenerateRequest("single", group.sharedValues(), group.candidates()));
            assertEquals(single.candidateFeatureValues(), batch.get(i).candidateFeatureValues());
        }
        var a = batch.get(0).candidateFeatureValues();
        check(a.get(0), List.of(0), 1, 1);
        check(a.get(1), List.of(-9), -1, -2);
        check(a.get(2), List.of(), 0, 0);
        assertTrue(batch.get(1).candidateFeatureValues().isEmpty());
        for (var row : batch.get(2).candidateFeatureValues()) check(row, List.of(-9), -1, -2);
        check(batch.get(3).candidateFeatureValues().get(0), List.of(), 0, 0);
    }

    @Test public void onlyHealthyRowsInvokeTheKernel() {
        AtomicInteger calls = new AtomicInteger();
        var counting = new AbstractBuiltinOperator("counted_find", 2, 2, true, false) {
            private final FindIndicesOperator find = new FindIndicesOperator();
            @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
                return find.infer(inputs);
            }
            @Override public Object evaluate(List<Object> args) {
                calls.incrementAndGet();
                return find.evaluate(args);
            }
        };
        var engine = FeatureDagEngine.init(CONFIG.replace("find_indices", "counted_find"),
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                        .addOperatorExtension(counting).propagateMissingInputs(true).build());
        var candidates = List.<Map<String,List<?>>>of(Map.of("app", List.of("A")), Map.of(), Map.of("app", List.of("Z")));
        engine.generate(new OnlineGenerateRequest("all-missing", Map.of(), candidates));
        assertEquals(0, calls.get());
        engine.generate(new OnlineGenerateRequest("mixed", Map.of("seq", List.of("A")), candidates));
        assertEquals(2, calls.get());
    }

    @Test public void emptyOutputWithLengthLimitRemainsEmpty() {
        var engine = engine(ExecutionEnvironment.OFFLINE, CONFIG.replace("\"dft\":-9", "\"dft\":-9,\"seq_max_length\":4"));
        var row = Map.<String,List<?>>of("seq", List.of(), "app",List.of("A"));
        check(engine.generate(new OfflineGenerateRequest("empty",row)).featureValues(), List.of(), 0, 0);
    }

    @Test public void columnarMissingInputsKeepCandidatePositionsAndSequenceLengthLimit() {
        var engine = engine(ExecutionEnvironment.ONLINE,
                CONFIG.replace("\"dft\":-9", "\"dft\":-9,\"seq_max_length\":2"));
        var shared = Map.of("seq", List.of("A", "A", "A", "B"));
        var ids = List.of("a", "b", "c", "d");
        var request = OnlineColumnarGenerateRequest.borrowed("mixed", shared, ids,
                Map.of("app", java.util.Arrays.asList("A", null, "B", "Z")));
        var mixed = engine.generateColumnarResult(request).candidateFeatureColumns();
        assertEquals(List.of(List.of(0, 1), List.of(-9), List.of(3), List.of()), mixed.get("idx"));
        assertEquals(List.of(1, -1, 1, 0), mixed.get("named"));
        var rows = engine.generateColumnar(request).candidateFeatureValues();
        for (int i = 0; i < ids.size(); i++) {
            assertEquals(rows.get(i).get("idx"), mixed.get("idx").get(i));
        }
        var absent = engine.generateColumnarResult(OnlineColumnarGenerateRequest.borrowed(
                "absent", shared, ids, Map.of()));
        assertEquals(List.of(-1, -1, -1, -1), absent.candidateFeatureColumns().get("named"));
        var empty = engine.generateColumnarResult(OnlineColumnarGenerateRequest.borrowed(
                "empty", shared, List.of(), Map.of()));
        assertEquals(List.of(), empty.candidateFeatureColumns().get("idx"));
    }

    @Test public void missingMayCrossInternalWithoutDefaultButRequestedOutputNeedsOne() {
        String noIdxDefault = CONFIG.replace(",\"dft\":-9", "");
        var internal = engine(ExecutionEnvironment.OFFLINE,
                noIdxDefault.replace("\"name\":\"idx\"", "\"name\":\"idx\",\"output_policy\":\"INTERNAL_ONLY\""));
        assertEquals(List.of(-1), internal.generate(new OfflineGenerateRequest("row", Map.of())).featureValues().get("named"));
        var root = engine(ExecutionEnvironment.OFFLINE, noIdxDefault);
        var failure = assertThrows(FeatureGenerationException.class,
                () -> root.generate(new OfflineGenerateRequest("row", Map.of())));
        assertTrue(failure.getMessage(), failure.getMessage().contains("idx"));
    }
}
