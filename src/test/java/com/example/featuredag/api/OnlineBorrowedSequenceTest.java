package com.example.featuredag.api;

import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.operator.builtin.AbstractBuiltinOperator;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.ExecutionResult;
import com.example.featuredag.runtime.ListSequenceValue;
import org.junit.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class OnlineBorrowedSequenceTest {
    private static final String CONFIG = """
            {"feature_set_name":"borrow","version":"1","features":[
              {"name":"s","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"n","definition_type":"DERIVED","type":"INT","expression":"get_seq_length(s)"},
              {"name":"head","definition_type":"DERIVED","type":"STRING",
               "expression":"first_element(slice_by_indices(s,[2,0,2]))"}
            ]}
            """;
    private static final String OUTPUT_CONFIG = """
            {"feature_set_name":"export","version":"1","features":[
              {"name":"s","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"full","definition_type":"DERIVED","type":"STRING","expression":"s","value_shape":"SEQUENCE"},
              {"name":"slice","definition_type":"DERIVED","type":"STRING","value_shape":"SEQUENCE",
               "expression":"slice_by_indices(s,[2,0,2])","seq_max_length":2}
            ]}
            """;

    private static final class Counted extends AbstractList<String> implements RandomAccess {
        private final List<String> values = new ArrayList<>(List.of("a", "b", "c", "d"));
        private final List<Integer> reads = new ArrayList<>();
        @Override public String get(int i) { reads.add(i); return values.get(i); }
        @Override public int size() { return values.size(); }
    }

    @Test
    public void borrowedRowAndColumnInputsOnlyReadTheSelectedElement() {
        var engine = FeatureDagEngine.init(CONFIG, InitOptions.online("borrow"));
        var values = new Counted();
        Map<String, List<?>> shared = Map.of("s", values);
        var expected = Map.of("n", List.of(4), "head", List.of("c"));
        var row = OnlineGenerateRequest.borrowed("r", shared, List.of(Map.of()));
        assertEquals(expected, engine.generate(row).featureValues());
        assertEquals(List.of(2), values.reads);
        var columns = OnlineColumnarGenerateRequest.borrowed("c", shared, List.of("id"), Map.of());
        assertEquals(expected, engine.generateColumnar(columns).featureValues());
        assertEquals(expected, engine.generateColumnarResult(columns).sharedFeatureValues());
        assertEquals(List.of(2, 2, 2), values.reads);
    }

    @Test
    public void borrowedSelectionsAndFullSequencesAreDetachedAtThePublicOutput() {
        var engine = FeatureDagEngine.init(OUTPUT_CONFIG, InitOptions.online("export"));
        var input = new ArrayList<>(List.of("a", "b", "c"));
        var row = OnlineGenerateRequest.borrowed("r", Map.of("s", input), List.of());
        var result = engine.generate(row).featureValues();
        input.clear();
        assertEquals(List.of("a", "b", "c"), result.get("full"));
        assertEquals(List.of("c", "a"), result.get("slice"));
        assertThrows(UnsupportedOperationException.class, result.get("slice")::clear);
    }

    @Test
    public void sharedSnapshotAndRawTraceStayValidAfterInputReuse() {
        var trace = new AtomicReference<ExecutionResult>();
        var engine = FeatureDagEngine.init(OUTPUT_CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                        .runtimeTraceObserver((id, plan, r) -> trace.set(r)).build());
        var values = new Counted();
        var snapshot = new OnlineGenerateRequest("snapshot", Map.of("s", values), List.of());
        engine.generate(OnlineGenerateRequest.borrowed("r", Map.of("s", values), List.of()));
        var internal = trace.get().feature("slice").raw();
        values.values.clear();
        assertEquals(List.of("c", "a", "c"), internal);
        assertEquals(List.of("c", "a"), engine.generate(snapshot).featureValues().get("slice"));
    }

    @Test
    public void copyingABorrowedSliceDetachesItsBackingList() {
        var values = new ArrayList<>(List.of("a", "b", "c"));
        var base = SequenceList.borrowed(values);
        var selected = base.select(null, 2, i -> 2 - i);
        assertThrows(UnsupportedOperationException.class, () -> base.set(0, "other"));
        var handle = new ListSequenceValue("snapshot", selected);
        var request = new OnlineGenerateRequest("r", Map.of("s", base, "picked", selected), List.of());
        values.clear();
        assertEquals(List.of("a", "b", "c"), request.sharedValues().get("s"));
        assertEquals(List.of("c", "b"), request.sharedValues().get("picked"));
        assertEquals(List.of("c", "b"), handle.values());
    }

    @Test
    public void extensionsCannotKeepAnAliasToTheSharedList() {
        var seen = new AtomicReference<List<?>>();
        var extension = new AbstractBuiltinOperator("inspect", 1, 1, true, true) {
            @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
                var input = inputs.getFirst();
                return new OperatorInference(input.outputType(), input.entityScopes(), input.valueShape());
            }
            @Override public Object evaluate(List<Object> arguments) {
                seen.set((List<?>) arguments.getFirst());
                return arguments.getFirst();
            }
        };
        var engine = FeatureDagEngine.init(CONFIG.replace("get_seq_length(s)", "get_seq_length(inspect(s))"),
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).addOperatorExtension(extension).build());
        var input = new Counted();
        engine.generate(OnlineGenerateRequest.borrowed("r", Map.of("s", input), List.of()));
        input.values.clear();
        assertEquals(List.of("a", "b", "c", "d"), seen.get());
        assertThrows(UnsupportedOperationException.class, seen.get()::clear);
    }

    @Test
    public void sequentialListsAvoidIndexedAccessOnTheCallerCollection() {
        var values = new LinkedList<>(List.of("a", "b", "c")) {
            @Override public String get(int index) { throw new AssertionError("indexed linked list"); }
        };
        var engine = FeatureDagEngine.init(CONFIG, InitOptions.online("linked"));
        var request = OnlineGenerateRequest.borrowed("r", Map.of("s", values), List.of());
        assertEquals(List.of("c"), engine.generate(request).featureValues().get("head"));
    }
}
