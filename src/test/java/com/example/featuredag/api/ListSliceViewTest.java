package com.example.featuredag.api;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.builtin.AbstractBuiltinOperator;
import com.example.featuredag.operator.builtin.SliceByIndicesOperator;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.ExecutionResult;
import com.example.featuredag.runtime.ListSequenceValue;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class ListSliceViewTest {
    private static final String CONFIG = """
            {"feature_set_name":"views","version":"1","features":[
              {"name":"s","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"keys","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"k","definition_type":"BASE","type":"STRING","entity_scopes":["ITEM"]},
              {"name":"picked","definition_type":"DERIVED","type":"STRING","value_shape":"SEQUENCE",
               "expression":"slice_by_indices(s,find_indices(keys,k))","seq_max_length":2},
              {"name":"n","definition_type":"DERIVED","type":"INT","expression":"get_seq_length(picked)"},
              {"name":"first","definition_type":"DERIVED","type":"STRING","expression":"first_element(picked)","dft":"empty"}
            ]}
            """;
    private static final List<String> VALUES = List.of("a", "b", "c", "d");
    private static final List<String> KEYS = List.of("x", "y", "x", "x");

    private static FeatureDagEngine engine(ExecutionEnvironment env, AtomicReference<ExecutionResult> trace) {
        return FeatureDagEngine.init(CONFIG, InitOptions.builder().environment(env)
                .propagateMissingInputs(true).runtimeTraceObserver((id, plan, result) -> trace.set(result)).build());
    }

    @Test
    public void onlinePreservesViewsThroughFirstScanAndIndexedRowsButExportsOnlyPrefixes() {
        var trace = new AtomicReference<ExecutionResult>();
        var engine = engine(ExecutionEnvironment.ONLINE, trace);
        var values = new ArrayList<>(VALUES);
        var request = new OnlineGenerateRequest("r", Map.of("s", values, "keys", KEYS),
                List.of(Map.of("k", List.of("x")), Map.of("k", List.of("x")), Map.of("k", List.of("z"))));
        values.clear();
        var rows = engine.generate(request).candidateFeatureValues();
        assertEquals(Map.of("picked", List.of("a", "c"), "n", List.of(3), "first", List.of("a")), rows.get(0));
        assertEquals(rows.get(0), rows.get(1));
        assertEquals(Map.of("picked", List.of(), "n", List.of(0), "first", List.of("empty")), rows.get(2));
        var raw = (List<?>) trace.get().feature("picked").raw();
        for (int i = 0; i < 2; i++) {
            assertTrue(raw.get(i) instanceof OperatorSequence);
            assertEquals("d", ((OperatorSequence) raw.get(i)).elementAt(2));
            assertFalse(rows.get(i).get("picked") instanceof OperatorSequence);
            assertThrows(UnsupportedOperationException.class, ((List<?>) raw.get(i))::clear);
        }
    }

    @Test
    public void sharedAndOfflineBatchKeepViewsAndDoNotExposeBorrowedInputs() {
        var trace = new AtomicReference<ExecutionResult>();
        var engine = engine(ExecutionEnvironment.OFFLINE, trace);
        var values = new ArrayList<>(VALUES);
        Map<String, List<?>> row = Map.of("s", values, "keys", KEYS, "k", List.of("x"));
        var one = engine.generate(OfflineGenerateRequest.borrowed("one", row)).featureValues();
        Object internal = trace.get().feature("picked").raw();
        assertTrue(internal instanceof OperatorSequence);
        var batch = engine.generateBatch(new OfflineBatchGenerateRequest("many", List.of(row, row))).rows();
        assertTrue(((List<?>) trace.get().feature("picked").raw()).get(1) instanceof OperatorSequence);
        values.clear();
        assertEquals(List.of("a", "c", "d"), internal);
        assertEquals(List.of("a", "c"), one.get("picked"));
        assertEquals(List.of(one, one), batch);
    }

    @Test
    public void nestedSelectionsKeepOrderDuplicatesNullsAndValidateEntireSuffix() {
        var source = new ListSequenceValue("s", Arrays.asList("a", null, "c"));
        var slice = new SliceByIndicesOperator();
        var indices = new ArrayList<>(List.of(2, 0, 2, 1));
        var first = slice.evaluate(List.of(source.raw(), indices));
        indices.clear();
        assertEquals(Arrays.asList("c", "a", "c", null), first);
        var nested = slice.evaluate(List.of(first, List.of(3L, 2.0, 0)));
        assertEquals(Arrays.asList(null, "c", "c"), nested);
        assertTrue(nested instanceof OperatorSequence);
        for (Object bad : Arrays.asList(null, -1, 3, 1.5, Double.NaN)) {
            assertThrows(IllegalArgumentException.class,
                    () -> slice.evaluate(List.of(source.raw(), Arrays.asList(0, bad))));
        }
        var external = new ArrayList<>(VALUES);
        var copy = slice.evaluate(List.of(external, List.of(1, 1)));
        external.clear();
        assertEquals(List.of("b", "b"), copy);
    }

    @Test
    public void consumersDecideWhetherToReadTheViewOrAnImmutableList() {
        var config = CONFIG.replace("first_element(picked)", "list_first(picked)");
        var listFirst = new AbstractBuiltinOperator("list_first", 1, 1, true, false) {
            @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
                return new OperatorInference(DataType.STRING, inputs.getFirst().entityScopes(), ValueShape.SCALAR);
            }
            @Override public Object evaluate(List<Object> arguments) {
                Object value = arguments.getFirst();
                assertFalse(value instanceof OperatorSequence);
                var list = (List<?>) value;
                assertThrows(UnsupportedOperationException.class, list::clear);
                return list.getFirst();
            }
        };
        var engine = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .addOperatorExtension(listFirst).build());
        List<Map<String, List<?>>> candidates = List.of(Map.of("k", List.of("x")), Map.of("k", List.of("x")));
        var groups = List.of(
                new OnlineRequestGroup("one", Map.of("s", VALUES, "keys", KEYS), candidates),
                new OnlineRequestGroup("two", Map.of("s", VALUES.reversed(), "keys", KEYS), candidates));
        var result = engine.generateBatch(new OnlineBatchGenerateRequest("batch", groups)).groupResults();
        assertEquals(List.of("a"), result.get(0).candidateFeatureValues().get(1).get("first"));
        assertEquals(List.of("d"), result.get(1).candidateFeatureValues().get(1).get("first"));
        assertEquals(List.of(3), result.get(1).candidateFeatureValues().get(1).get("n"));
    }

    @Test
    public void candidateWithInvalidLastPositionFallsBackWithoutAffectingItsNeighbors() {
        var config = CONFIG.replace("\"seq_max_length\":2", "\"seq_max_length\":2,\"dft\":\"bad\"");
        var engine = FeatureDagEngine.init(config, InitOptions.online("views"));
        var rows = engine.generate(new OnlineGenerateRequest("r",
                Map.of("s", List.of("a", "b"), "keys", KEYS),
                List.of(Map.of("k", List.of("y")), Map.of("k", List.of("x")), Map.of("k", List.of("y")))))
                .candidateFeatureValues();
        assertEquals(List.of("b"), rows.get(0).get("first"));
        assertEquals(List.of("bad"), rows.get(1).get("first"));
        assertEquals(rows.get(0), rows.get(2));
    }

    @Test
    public void snapshotIsSharedOnlyAfterTheRequestHasFrozenTheInput() {
        var values = new ArrayList<>(VALUES);
        var request = new OnlineGenerateRequest("r", Map.of("s", values), List.of());
        var frozen = request.sharedValues().get("s");
        var handle = new ListSequenceValue("r", frozen);
        values.clear();
        assertEquals(VALUES, handle.values());
        assertSame(frozen, handle.values());
    }
}
