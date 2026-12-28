package com.example.featuredag.api;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.internal.Jdk8Compat;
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
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class ListSliceViewTest {
    private static final String CONFIG = "{\"feature_set_name\":\"views\",\"version\":\"1\",\"features\":[\n"
            + "  {\"name\":\"s\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"keys\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"k\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"name\":\"picked\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\n"
            + "   \"expression\":\"slice_by_indices(s,find_indices(keys,k))\",\"seq_max_length\":2},\n"
            + "  {\"name\":\"n\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"get_seq_length(picked)\"},\n"
            + "  {\"name\":\"first\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\"expression\":\"first_element(picked)\",\"dft\":\"empty\"}\n"
            + "]}\n";
    private static final List<String> VALUES = Jdk8Compat.listOf("a", "b", "c", "d");
    private static final List<String> KEYS = Jdk8Compat.listOf("x", "y", "x", "x");

    private static FeatureDagEngine engine(ExecutionEnvironment env, AtomicReference<ExecutionResult> trace) {
        return FeatureDagEngine.init(CONFIG, InitOptions.builder().environment(env)
                .propagateMissingInputs(true).runtimeTraceObserver((id, plan, result) -> trace.set(result)).build());
    }

    @Test
    public void onlinePreservesViewsThroughFirstScanAndIndexedRowsButExportsOnlyPrefixes() {
        AtomicReference<ExecutionResult> trace = new AtomicReference<ExecutionResult>();
        FeatureDagEngine engine = engine(ExecutionEnvironment.ONLINE, trace);
        List<String> values = new ArrayList<String>(VALUES);
        OnlineGenerateRequest request = new OnlineGenerateRequest(
                "r",
                Jdk8Compat.<String, List<?>>mapOf("s", values, "keys", KEYS),
                Jdk8Compat.<Map<String, List<?>>>listOf(
                        Jdk8Compat.<String, List<?>>mapOf("k", Jdk8Compat.listOf("x")),
                        Jdk8Compat.<String, List<?>>mapOf("k", Jdk8Compat.listOf("x")),
                        Jdk8Compat.<String, List<?>>mapOf("k", Jdk8Compat.listOf("z"))));
        values.clear();
        List<Map<String, List<?>>> rows = engine.generate(request).candidateFeatureValues();
        assertEquals(
                Jdk8Compat.<String, List<?>>mapOf(
                        "picked", Jdk8Compat.listOf("a", "c"),
                        "n", Jdk8Compat.listOf(3),
                        "first", Jdk8Compat.listOf("a")),
                rows.get(0));
        assertEquals(rows.get(0), rows.get(1));
        assertEquals(
                Jdk8Compat.<String, List<?>>mapOf(
                        "picked", Jdk8Compat.<Object>listOf(),
                        "n", Jdk8Compat.listOf(0),
                        "first", Jdk8Compat.listOf("empty")),
                rows.get(2));
        List<?> raw = (List<?>) trace.get().feature("picked").raw();
        for (int i = 0; i < 2; i++) {
            assertTrue(raw.get(i) instanceof OperatorSequence);
            assertEquals("d", ((OperatorSequence) raw.get(i)).elementAt(2));
            assertFalse(rows.get(i).get("picked") instanceof OperatorSequence);
            final List<?> view = (List<?>) raw.get(i);
            assertThrows(UnsupportedOperationException.class, view::clear);
        }
    }

    @Test
    public void sharedAndOfflineBatchKeepViewsAndDoNotExposeBorrowedInputs() {
        AtomicReference<ExecutionResult> trace = new AtomicReference<ExecutionResult>();
        FeatureDagEngine engine = engine(ExecutionEnvironment.OFFLINE, trace);
        List<String> values = new ArrayList<String>(VALUES);
        Map<String, List<?>> row = Jdk8Compat.<String, List<?>>mapOf(
                "s", values, "keys", KEYS, "k", Jdk8Compat.listOf("x"));
        Map<String, List<?>> one = engine.generate(OfflineGenerateRequest.borrowed("one", row)).featureValues();
        Object internal = trace.get().feature("picked").raw();
        assertTrue(internal instanceof OperatorSequence);
        List<Map<String, List<?>>> batch = engine.generateBatch(
                new OfflineBatchGenerateRequest("many", Jdk8Compat.<Map<String, List<?>>>listOf(row, row))).rows();
        assertTrue(((List<?>) trace.get().feature("picked").raw()).get(1) instanceof OperatorSequence);
        values.clear();
        assertEquals(Jdk8Compat.listOf("a", "c", "d"), internal);
        assertEquals(Jdk8Compat.listOf("a", "c"), one.get("picked"));
        assertEquals(Jdk8Compat.<Map<String, List<?>>>listOf(one, one), batch);
    }

    @Test
    public void nestedSelectionsKeepOrderDuplicatesNullsAndValidateEntireSuffix() {
        ListSequenceValue source = new ListSequenceValue("s", Arrays.asList("a", null, "c"));
        SliceByIndicesOperator slice = new SliceByIndicesOperator();
        List<Integer> indices = new ArrayList<Integer>(Jdk8Compat.listOf(2, 0, 2, 1));
        Object first = slice.evaluate(Jdk8Compat.<Object>listOf(source.raw(), indices));
        indices.clear();
        assertEquals(Arrays.asList("c", "a", "c", null), first);
        Object nested = slice.evaluate(Jdk8Compat.<Object>listOf(first, Jdk8Compat.<Object>listOf(3L, 2.0, 0)));
        assertEquals(Arrays.asList(null, "c", "c"), nested);
        assertTrue(nested instanceof OperatorSequence);
        for (Object bad : Arrays.<Object>asList(null, -1, 3, 1.5, Double.NaN)) {
            assertThrows(IllegalArgumentException.class,
                    () -> slice.evaluate(Jdk8Compat.<Object>listOf(source.raw(), Arrays.<Object>asList(0, bad))));
        }
        List<String> external = new ArrayList<String>(VALUES);
        Object copy = slice.evaluate(Jdk8Compat.<Object>listOf(external, Jdk8Compat.listOf(1, 1)));
        external.clear();
        assertEquals(Jdk8Compat.listOf("b", "b"), copy);
    }

    @Test
    public void consumersDecideWhetherToReadTheViewOrAnImmutableList() {
        String config = CONFIG.replace("first_element(picked)", "list_first(picked)");
        AbstractBuiltinOperator listFirst = new AbstractBuiltinOperator("list_first", 1, 1, true, false) {
            @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
                return new OperatorInference(DataType.STRING, Jdk8Compat.first(inputs).entityScopes(), ValueShape.SCALAR);
            }
            @Override public Object evaluate(List<Object> arguments) {
                Object value = Jdk8Compat.first(arguments);
                assertFalse(value instanceof OperatorSequence);
                List<?> list = (List<?>) value;
                assertThrows(UnsupportedOperationException.class, list::clear);
                return Jdk8Compat.first(list);
            }
        };
        FeatureDagEngine engine = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .addOperatorExtension(listFirst).build());
        List<Map<String, List<?>>> candidates = Jdk8Compat.<Map<String, List<?>>>listOf(
                Jdk8Compat.<String, List<?>>mapOf("k", Jdk8Compat.listOf("x")),
                Jdk8Compat.<String, List<?>>mapOf("k", Jdk8Compat.listOf("x")));
        List<String> reversedValues = new ArrayList<String>(VALUES);
        Collections.reverse(reversedValues);
        List<OnlineRequestGroup> groups = Jdk8Compat.listOf(
                new OnlineRequestGroup("one", Jdk8Compat.<String, List<?>>mapOf("s", VALUES, "keys", KEYS), candidates),
                new OnlineRequestGroup(
                        "two",
                        Jdk8Compat.<String, List<?>>mapOf("s", Collections.unmodifiableList(reversedValues), "keys", KEYS),
                        candidates));
        List<GenerateResult> result = engine.generateBatch(new OnlineBatchGenerateRequest("batch", groups)).groupResults();
        assertEquals(Jdk8Compat.listOf("a"), result.get(0).candidateFeatureValues().get(1).get("first"));
        assertEquals(Jdk8Compat.listOf("d"), result.get(1).candidateFeatureValues().get(1).get("first"));
        assertEquals(Jdk8Compat.listOf(3), result.get(1).candidateFeatureValues().get(1).get("n"));
    }

    @Test
    public void candidateWithInvalidLastPositionFallsBackWithoutAffectingItsNeighbors() {
        String config = CONFIG.replace("\"seq_max_length\":2", "\"seq_max_length\":2,\"dft\":\"bad\"");
        FeatureDagEngine engine = FeatureDagEngine.init(config, InitOptions.online("views"));
        List<Map<String, List<?>>> rows = engine.generate(new OnlineGenerateRequest("r",
                Jdk8Compat.<String, List<?>>mapOf("s", Jdk8Compat.listOf("a", "b"), "keys", KEYS),
                Jdk8Compat.<Map<String, List<?>>>listOf(
                        Jdk8Compat.<String, List<?>>mapOf("k", Jdk8Compat.listOf("y")),
                        Jdk8Compat.<String, List<?>>mapOf("k", Jdk8Compat.listOf("x")),
                        Jdk8Compat.<String, List<?>>mapOf("k", Jdk8Compat.listOf("y")))))
                .candidateFeatureValues();
        assertEquals(Jdk8Compat.listOf("b"), rows.get(0).get("first"));
        assertEquals(Jdk8Compat.listOf("bad"), rows.get(1).get("first"));
        assertEquals(rows.get(0), rows.get(2));
    }

    @Test
    public void snapshotIsSharedOnlyAfterTheRequestHasFrozenTheInput() {
        List<String> values = new ArrayList<String>(VALUES);
        OnlineGenerateRequest request = new OnlineGenerateRequest(
                "r",
                Jdk8Compat.<String, List<?>>mapOf("s", values),
                Jdk8Compat.<Map<String, List<?>>>listOf());
        List<?> frozen = request.sharedValues().get("s");
        ListSequenceValue handle = new ListSequenceValue("r", frozen);
        values.clear();
        assertEquals(VALUES, handle.values());
        assertSame(frozen, handle.values());
    }
}
