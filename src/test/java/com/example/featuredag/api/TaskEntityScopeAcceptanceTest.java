package com.example.featuredag.api;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.BatchDomain;
import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.InMemoryRuntimeObserver;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class TaskEntityScopeAcceptanceTest {
    private static final String CONFIG = """
            {"feature_set_name":"ranking","version":"1","features":[
              {"name":"history","type":"INT","definition_type":"BASE","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"weight","type":"BIGINT","definition_type":"BASE","entity_scopes":["TASK"]},
              {"name":"score","type":"BIGINT","definition_type":"BASE","entity_scopes":["ITEM"]},
              {"name":"users","type":"INT","definition_type":"DERIVED","expression":"count_distinct(history)","output_policy":"OUTPUT"},
              {"name":"factor","type":"BIGINT","definition_type":"DERIVED","expression":"add(users,weight)","output_policy":"OUTPUT"},
              {"name":"rank","type":"BIGINT","definition_type":"DERIVED","expression":"mul(factor,score)","output_policy":"OUTPUT"}]}
            """;
    private static final Map<String, List<?>> SHARED = Map.of("history", List.of(1, 2, 1));
    private static final Map<String, List<?>> ITEM = Map.of("score", List.of(3L));

    private static OnlineTaskInput task(long weight, int candidates) {
        return new OnlineTaskInput("A", Map.of("weight", List.of(weight)), Collections.nCopies(candidates, ITEM));
    }

    @Test
    public void comparesEveryOutputWithOldPerTaskCallsAndOfflineRows() {
        var online = FeatureDagEngine.init(CONFIG, InitOptions.online("online"));
        var old = FeatureDagEngine.init(CONFIG.replace("TASK", "SCENE"), InitOptions.online("old"));
        var offline = FeatureDagEngine.init(CONFIG, InitOptions.offline("offline"));
        var groups = List.of(new OnlineTaskGroupInput("g0", SHARED, List.of()),
                new OnlineTaskGroupInput("g1", SHARED, List.of(task(10, 2), task(20, 1), task(50, 0))),
                new OnlineTaskGroupInput("g2", Map.of("history", List.of(1)), List.of(task(7, 1))));
        for (var request : List.of(new OnlineTaskBatchGenerateRequest("batch", groups),
                OnlineTaskBatchGenerateRequest.borrowed("batch", groups))) {
            var result = online.generateTaskBatch(request).groupResults();
            assertEquals(groups.size(), result.size());
            List<Map<String, List<?>>> rows = new ArrayList<>(), expected = new ArrayList<>();
            for (int g = 0; g < groups.size(); g++) {
                var group = groups.get(g);
                var output = result.get(g);
                assertEquals(group.executionId(), output.executionId());
                assertEquals(group.tasks().size(), output.taskResults().size());
                assertEquals(List.of(g == 2 ? 1 : 2), output.featureValues().get("users"));
                for (int t = 0; t < group.tasks().size(); t++) {
                    var task = group.tasks().get(t);
                    var actual = output.taskResults().get(t);
                    var shared = new HashMap<>(group.sharedValues());
                    shared.putAll(task.taskValues());
                    var reference = old.generate(new OnlineGenerateRequest("r", shared, task.candidates()));
                    assertEquals(task.taskId(), actual.taskId());
                    assertEquals(reference.featureValues().get("factor"), actual.featureValues().get("factor"));
                    assertEquals(reference.candidateFeatureValues(), actual.candidateFeatureValues());
                    for (int i = 0; i < task.candidates().size(); i++) {
                        var row = new HashMap<>(shared);
                        row.putAll(task.candidates().get(i));
                        rows.add(row);
                        var all = new HashMap<>(output.featureValues());
                        all.putAll(actual.featureValues());
                        all.putAll(actual.candidateFeatureValues().get(i));
                        expected.add(all);
                        assertEquals(all, offline.generate(new OfflineGenerateRequest("row", row)).featureValues());
                    }
                }
            }
            assertEquals(expected, offline.generateBatch(new OfflineBatchGenerateRequest("batch", rows)).rows());
        }
        assertTrue(online.generateTaskBatch(new OnlineTaskBatchGenerateRequest("empty", List.of())).groupResults().isEmpty());
    }

    @Test
    public void classifiesReachableSourcesAndGuardsAllLegacyOnlineEntrypoints() {
        var engine = FeatureDagEngine.init(CONFIG, InitOptions.online("full"));
        assertEquals(Set.of("history"), engine.requiredSharedInputNames());
        assertEquals(Set.of("weight"), engine.requiredTaskInputNames());
        assertEquals(Set.of("score"), engine.requiredCandidateInputNames());
        var row = new OnlineGenerateRequest("r", SHARED, List.of(ITEM));
        var batch = new OnlineBatchGenerateRequest("r", List.of(new OnlineRequestGroup("g", SHARED, List.of(ITEM))));
        var column = new OnlineColumnarGenerateRequest("r", SHARED, List.of("i"), ITEM);
        assertRejected(() -> engine.generate(row));
        assertRejected(() -> engine.generateBatch(batch));
        assertRejected(() -> engine.generateColumnar(column));
        assertRejected(() -> engine.generateColumnarResult(column));

        var pruned = FeatureDagEngine.init(CONFIG, InitOptions.builder().planId("pruned")
                .environment(ExecutionEnvironment.ONLINE).targetFeatures(Set.of("users")).build());
        assertTrue(pruned.requiredTaskInputNames().isEmpty());
        assertEquals(List.of(2), pruned.generate(row).featureValues().get("users"));
        assertEquals(List.of(2), pruned.generateBatch(batch).groupResults().getFirst().featureValues().get("users"));
        assertEquals(List.of(2), pruned.generateColumnar(column).featureValues().get("users"));
        assertNotNull(pruned.generateColumnarResult(column));
    }

    private static void assertRejected(Runnable call) {
        var failure = assertThrows(FeatureGenerationException.class, call::run);
        assertTrue(failure.getMessage(), failure.getMessage().contains("generateTaskBatch"));
    }

    @Test
    public void processesOneGroupTenTasksAndOneThousandCandidates() {
        var observer = new InMemoryRuntimeObserver(1);
        var engine = FeatureDagEngine.init(CONFIG, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .planId("rows").runtimeObserver(observer).build());
        var group = new OnlineTaskGroupInput("g", SHARED, Collections.nCopies(10, task(10, 100)));
        engine.generateTaskBatch(OnlineTaskBatchGenerateRequest.borrowed("rows", List.of(group)));
        var diag = observer.latest();
        assertEquals(1, diag.groupCount());
        assertEquals(10, diag.taskCount());
        assertEquals(1000, diag.candidateCount());
        var rows = new HashMap<BatchDomain, Integer>();
        for (var node : diag.nodes()) {
            if (node.batchDomain() != null) rows.merge(node.batchDomain(), node.batchRowCount(), Integer::sum);
        }
        assertEquals(Map.of(BatchDomain.ONLINE_REQUEST, 1, BatchDomain.ONLINE_TASK, 10,
                BatchDomain.ONLINE_CANDIDATE, 1000), rows);
    }

    @Test
    public void taskSequenceLengthsDefaultsAndPublicWidthsStayPerTask() {
        String config = """
                {"feature_set_name":"widths","version":"1","features":[
                  {"name":"seq","type":"INT","definition_type":"BASE","value_shape":"SEQUENCE","entity_scopes":["TASK"]},
                  {"name":"sz","type":"BIGINT","definition_type":"DERIVED","expression":"get_seq_length(seq)","output_policy":"OUTPUT"},
                  {"name":"positions","type":"DOUBLE","value_shape":"SEQUENCE","seq_max_length":2,
                   "definition_type":"DERIVED","expression":"find_indices(seq,3)","output_policy":"OUTPUT"},
                  {"name":"first","type":"BIGINT","definition_type":"DERIVED","expression":"first_element(seq)","dft":-1,"output_policy":"OUTPUT"}]}
                """;
        var group = new OnlineTaskGroupInput("g", Map.of(), List.of(
                new OnlineTaskInput("empty", Map.of("seq", List.of()), List.of()),
                new OnlineTaskInput("full", Map.of("seq", List.of(3, 3, 3)), List.of())));
        var req = new OnlineTaskBatchGenerateRequest("batch", List.of(group));
        var engine = FeatureDagEngine.init(config, InitOptions.online("widths"));
        var tasks = engine.generateTaskBatch(req).groupResults().getFirst().taskResults();
        assertEquals(Map.of("sz", List.of(0L), "positions", List.of(), "first", List.of(-1L)), tasks.get(0).featureValues());
        assertEquals(Map.of("sz", List.of(3L), "positions", List.of(0.0, 1.0), "first", List.of(3L)), tasks.get(1).featureValues());
    }

    @Test
    public void failingTaskCarriesItsOriginalIdentityAcrossFilteredRows() {
        String config = """
                {"feature_set_name":"failure","version":"1","features":[
                  {"name":"v","type":"DOUBLE","definition_type":"BASE","entity_scopes":["TASK"]},
                  {"name":"safe","type":"BIGINT","definition_type":"DERIVED",
                   "expression":"add(to_bigint(v),1)","dft":-100,"output_policy":"OUTPUT"}]}
                """;
        var group = new OnlineTaskGroupInput("group-west", Map.of(), List.of(
                new OnlineTaskInput("before", Map.of("v", List.of(5)), List.of()),
                new OnlineTaskInput("task-invalid", Map.of("v", List.of(Double.NaN)), List.of()),
                new OnlineTaskInput("after", Map.of("v", List.of(7)), List.of())));
        var request = new OnlineTaskBatchGenerateRequest("batch", List.of(group));
        var engine = FeatureDagEngine.init(config, InitOptions.online("recover"));
        var tasks = engine.generateTaskBatch(request).groupResults().getFirst().taskResults();
        assertEquals(List.of(6L, -100L, 8L), tasks.stream()
                .map(t -> t.featureValues().get("safe").getFirst()).toList());
        var strict = FeatureDagEngine.init(config.replace(":-100", ":null"), InitOptions.online("strict"));
        var failure = assertThrows(FeatureGenerationException.class, () -> strict.generateTaskBatch(request));
        assertEquals("safe", failure.featureName());
        assertTrue(failure.getMessage(), failure.getMessage().contains("task-invalid"));
        assertTrue(failure.getMessage(), failure.getMessage().contains("group-west"));
    }

    @Test
    public void missingCandidateSourceIdentifiesGroupTaskAndCandidate() {
        var invalid = new OnlineTaskInput("missing-score", Map.of("weight", List.of(9L)), List.of(ITEM, Map.of()));
        var request = new OnlineTaskBatchGenerateRequest("b", List.of(
                new OnlineTaskGroupInput("my-group", SHARED, List.of(task(8, 3), invalid))));
        var engine = FeatureDagEngine.init(CONFIG, InitOptions.online("missing"));
        var failure = assertThrows(FeatureGenerationException.class, () -> engine.generateTaskBatch(request));
        String message = failure.getMessage();
        assertTrue(message, message.contains("missing-score"));
        assertTrue(message, message.contains("my-group"));
        assertTrue(message, message.contains("candidate 1"));
    }

    @Test
    public void borrowedTaskSequenceResultSurvivesCallerReusingInput() {
        String config = """
                {"feature_set_name":"raw","version":"1","features":[
                  {"name":"seq","type":"INT","definition_type":"BASE","entity_scopes":["TASK"],"value_shape":"SEQUENCE"},
                  {"name":"copy","type":"INT","definition_type":"DERIVED","expression":"seq",
                   "value_shape":"SEQUENCE","output_policy":"OUTPUT"}]}
                """;
        var sequence = new ArrayList<>(List.of(1, 2, 3));
        var task = new OnlineTaskInput("t", Map.of("seq", sequence), List.of());
        var engine = FeatureDagEngine.init(config, InitOptions.online("raw"));
        var request = OnlineTaskBatchGenerateRequest.borrowed("r", List.of(
                new OnlineTaskGroupInput("g", Map.of(), List.of(task))));
        var result = engine.generateTaskBatch(request);
        sequence.clear();
        var copy = result.groupResults().getFirst().taskResults().getFirst().featureValues().get("copy");
        assertEquals(List.of(1, 2, 3), copy);
        assertThrows(UnsupportedOperationException.class, copy::clear);
    }

    @Test
    public void ignoresUnusedBindingsOnOtherLevelsIncludingMixedScopes() {
        String mixed = CONFIG.replace("[\"TASK\"]", "[\"USER\",\"TASK\"]")
                .replace("[\"ITEM\"]", "[\"ITEM\",\"TASK\"]");
        var engine = FeatureDagEngine.init(mixed, InitOptions.online("mixed"));
        var task = new OnlineTaskInput("t", Map.of("score", List.of("unused"), "weight", List.of(10L)), List.of(ITEM));
        var group = new OnlineTaskGroupInput("g", Map.of("history", List.of(1, 2, 1),
                "weight", List.of("unused"), "score", List.of("unused")), List.of(task));
        var result = engine.generateTaskBatch(new OnlineTaskBatchGenerateRequest("r", List.of(group)));
        assertEquals(List.of(36L), result.groupResults().getFirst().taskResults().getFirst()
                .candidateFeatureValues().getFirst().get("rank"));
    }

    @Test
    public void extensionCanProduceTaskDomainFromRequestInputAndFailedLiteral() {
        String config = """
                {"feature_set_name":"extension","version":"1","features":[
                  {"name":"user","type":"INT","definition_type":"BASE","entity_scopes":["USER"]},
                  {"name":"rank","type":"INT","definition_type":"DERIVED","expression":"each_task(user)","output_policy":"OUTPUT"},
                  {"name":"fallback","type":"INT","definition_type":"DERIVED",
                   "expression":"each_task(to_int(9999999999))","dft":-1,"output_policy":"OUTPUT"}]}
                """;
        var options = InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .addOperatorExtension(new PerTaskOperator()).build();
        var engine = FeatureDagEngine.init(config, options);
        assertRejected(() -> engine.generate(new OnlineGenerateRequest("old", Map.of("user", List.of(7)), List.of())));
        var noValues = new OnlineTaskInput("same", Map.of(), List.of());
        var group = new OnlineTaskGroupInput("g", Map.of("user", List.of(7)), List.of(noValues, noValues));
        var result = engine.generateTaskBatch(new OnlineTaskBatchGenerateRequest("r", List.of(group))).groupResults().getFirst();
        assertTrue(result.featureValues().isEmpty());
        for (var task : result.taskResults()) {
            assertEquals(Map.of("rank", List.of(7), "fallback", List.of(-1)), task.featureValues());
        }
    }

    private static final class PerTaskOperator implements OperatorDefinition {
        @Override public String name() { return "each_task"; }
        @Override public int minArguments() { return 1; }
        @Override public int maxArguments() { return 1; }
        @Override public boolean deterministic() { return true; }
        @Override public boolean supportsSequenceView() { return false; }
        @Override public OperatorInference infer(List<OperatorInputMetadata> arguments) {
            return new OperatorInference(DataType.INT, Set.of(EntityScope.TASK), ValueShape.SCALAR);
        }
        @Override public Object evaluate(List<Object> arguments) { return arguments.getFirst(); }
    }
}
