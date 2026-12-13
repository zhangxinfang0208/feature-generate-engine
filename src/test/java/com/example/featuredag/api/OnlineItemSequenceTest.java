package com.example.featuredag.api;

import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.builtin.AbstractBuiltinOperator;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.ExecutionResult;
import org.junit.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class OnlineItemSequenceTest {
    private static final String CONFIG = """
            {"feature_set_name":"item-views","version":"1","features":[
              {"name":"tags","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["ITEM"]},
              {"name":"head","definition_type":"DERIVED","type":"STRING",
               "expression":"first_element(slice_by_indices(tags,[2,0,2]))","dft":"none"}
            ]}
            """;
    private static final String OUTPUTS = """
            {"feature_set_name":"item-output","version":"1","features":[
              {"name":"tags","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["ITEM"]},
              {"name":"full","definition_type":"DERIVED","type":"STRING","value_shape":"SEQUENCE","expression":"tags"},
              {"name":"pick","definition_type":"DERIVED","type":"STRING","value_shape":"SEQUENCE",
               "expression":"slice_by_indices(tags,[2,0,2])","seq_max_length":2}
            ]}
            """;

    private static final class Counted<T> extends AbstractList<T> implements RandomAccess {
        private final List<T> values;
        private final List<Integer> reads = new ArrayList<>();
        Counted(List<T> values) { this.values = values; }
        @Override public int size() { return values.size(); }
        @Override public T get(int index) { reads.add(index); return values.get(index); }
    }

    private static OnlineColumnarGenerateRequest columns(List<?> tags) {
        return OnlineColumnarGenerateRequest.borrowed("col", Map.of(),
                Collections.nCopies(tags.size(), "id"), Map.of("tags", tags));
    }

    @Test
    public void rowsAndBothColumnarEntriesReadOnlyTheSelectedItemElement() {
        var engine = FeatureDagEngine.init(CONFIG, InitOptions.online("items"));
        var a = new Counted<>(List.of("a", "b", "c"));
        var b = new Counted<>(List.of("x", "y", "z"));
        var rows = OnlineGenerateRequest.borrowed("row", Map.of(),
                List.of(Map.of("tags", a), Map.of("tags", b)));
        var expected = List.of(Map.of("head", List.of("c")), Map.of("head", List.of("z")));
        assertEquals(expected, engine.generate(rows).candidateFeatureValues());
        var request = columns(List.of(a, b));
        assertEquals(expected, engine.generateColumnar(request).candidateFeatureValues());
        assertEquals(List.of("c", "z"), engine.generateColumnarResult(request).candidateFeatureColumns().get("head"));
        assertEquals(List.of(2, 2, 2), a.reads);
        assertEquals(a.reads, b.reads);
    }

    @Test
    public void eachCellIsReadOnceAndMissingValuesStayDistinctFromEmptyLists() {
        String config = """
                {"feature_set_name":"length","version":"1","features":[
                  {"name":"tags","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE",
                   "entity_scopes":["ITEM"],"dft":"missing"},
                  {"name":"n","definition_type":"DERIVED","type":"INT","expression":"get_seq_length(tags)","dft":-1}
                ]}
                """;
        for (boolean propagate : List.of(false, true)) {
            var engine = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                    .propagateMissingInputs(propagate).build());
            var input = new Counted<>(Arrays.asList(List.of("a", "b"), null, List.of(), null));
            var result = engine.generateColumnarResult(columns(input));
            var rows = engine.generate(OnlineGenerateRequest.borrowed("rows", Map.of(),
                    List.of(Map.of("tags", List.of("a", "b")), Map.of(), Map.of("tags", List.of()), Map.of())));
            assertEquals(List.of(2, -1, 0, -1), result.candidateFeatureColumns().get("n"));
            assertEquals(rows.candidateFeatureValues(), engine.generateColumnar(columns(
                    Arrays.asList(List.of("a", "b"), null, List.of(), null))).candidateFeatureValues());
            assertEquals(List.of(0, 1, 2, 3), input.reads);
            var empty = engine.generateColumnarResult(columns(List.of()));
            assertEquals(List.of(), empty.candidateFeatureColumns().get("n"));
        }
    }

    @Test
    public void bothOutputsDetachRawSequencesAndTruncatedSlices() {
        var engine = FeatureDagEngine.init(OUTPUTS, InitOptions.online("items"));
        var input = new ArrayList<>(List.of("a", "b", "c"));
        var request = columns(List.of(input));
        var rows = engine.generateColumnar(request).candidateFeatureValues();
        var cols = engine.generateColumnarResult(request).candidateFeatureColumns();
        input.clear();
        assertEquals(Map.of("full", List.of("a", "b", "c"), "pick", List.of("c", "a")), rows.getFirst());
        for (var entry : rows.getFirst().entrySet()) {
            assertEquals(List.of(entry.getValue()), cols.get(entry.getKey()));
            assertThrows(UnsupportedOperationException.class, ((List<?>) cols.get(entry.getKey()).getFirst())::clear);
        }
    }

    @Test
    public void traceRetainsStableItemValuesAfterTheCallerReusesItsInput() {
        var trace = new AtomicReference<ExecutionResult>();
        var engine = FeatureDagEngine.init(OUTPUTS, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .runtimeTraceObserver((id, plan, result) -> trace.set(result)).build());
        var input = new ArrayList<>(List.of("a", "b", "c"));
        engine.generateColumnarResult(columns(List.of(input)));
        var columnTrace = trace.get();
        engine.generate(OnlineGenerateRequest.borrowed("r", Map.of(), List.of(Map.of("tags", input))));
        input.clear();
        for (var execution : List.of(columnTrace, trace.get())) {
            assertEquals(List.of(List.of("a", "b", "c")), execution.feature("full").raw());
            assertEquals(List.of(List.of("c", "a", "c")), execution.feature("pick").raw());
        }
    }

    @Test
    public void extensionsRetainOnlySnapshotsOfBorrowedItemSequences() {
        var seen = new AtomicReference<List<?>>();
        var inspect = new AbstractBuiltinOperator("inspect_item", 1, 1, true, true) {
            @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
                var input = inputs.getFirst();
                return new OperatorInference(input.outputType(), input.entityScopes(), input.valueShape());
            }
            @Override public Object evaluate(List<Object> args) {
                seen.set((List<?>) args.getFirst());
                return args.getFirst();
            }
        };
        var config = CONFIG.replace("slice_by_indices(tags,", "slice_by_indices(inspect_item(tags),");
        var engine = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .addOperatorExtension(inspect).build());
        var tags = new ArrayList<>(List.of("a", "b", "c"));
        assertEquals(List.of("c"), engine.generateColumnarResult(columns(List.of(tags)))
                .candidateFeatureColumns().get("head"));
        tags.clear();
        assertEquals(List.of("a", "b", "c"), seen.get());
        assertThrows(UnsupportedOperationException.class, seen.get()::clear);
    }

    @Test
    public void invalidSuffixOnlyAffectsThatCandidateAndMatchesOffline() {
        String config = CONFIG.replace("[2,0,2]", "[0,2]");
        var online = FeatureDagEngine.init(config, InitOptions.online("item"));
        var offline = FeatureDagEngine.init(config, InitOptions.offline("item"));
        var values = List.of(List.of("a", "b", "c"), List.of("short"), List.of("x", "y", "z"));
        var result = online.generateColumnarResult(columns(values)).candidateFeatureColumns().get("head");
        assertEquals(List.of("a", "none", "x"), result);
        for (int i = 0; i < values.size(); i++) {
            var row = new OfflineGenerateRequest("row", Map.of("tags", values.get(i)));
            assertEquals(List.of(result.get(i)), offline.generate(row).featureValues().get("head"));
        }
    }

    @Test
    public void sequentialColumnsAndCellsAvoidRepeatedIndexedReads() {
        var tags = new LinkedList<>(List.of("a", "b", "c")) {
            @Override public String get(int index) { throw new AssertionError("indexed cell"); }
        };
        var column = new LinkedList<List<String>>(List.of(tags)) {
            @Override public List<String> get(int index) { throw new AssertionError("indexed column"); }
        };
        var engine = FeatureDagEngine.init(CONFIG, InitOptions.online("items"));
        assertEquals(List.of("c"), engine.generateColumnarResult(columns(column)).candidateFeatureColumns().get("head"));
    }
}
