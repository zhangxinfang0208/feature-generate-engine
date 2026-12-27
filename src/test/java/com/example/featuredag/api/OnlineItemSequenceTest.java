package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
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
    private static final String CONFIG = ""
            + "{\"feature_set_name\":\"item-views\",\"version\":\"1\",\"features\":[\n"
            + "  {\"name\":\"tags\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"name\":\"head\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\n"
            + "   \"expression\":\"first_element(slice_by_indices(tags,[2,0,2]))\",\"dft\":\"none\"}\n"
            + "]}\n";
    private static final String OUTPUTS = ""
            + "{\"feature_set_name\":\"item-output\",\"version\":\"1\",\"features\":[\n"
            + "  {\"name\":\"tags\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"name\":\"full\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"expression\":\"tags\"},\n"
            + "  {\"name\":\"pick\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\n"
            + "   \"expression\":\"slice_by_indices(tags,[2,0,2])\",\"seq_max_length\":2}\n"
            + "]}\n";

    private static final class Counted<T> extends AbstractList<T> implements RandomAccess {
        private final List<T> values;
        private final List<Integer> reads = new ArrayList<Integer>();
        Counted(List<T> values) { this.values = values; }
        @Override public int size() { return values.size(); }
        @Override public T get(int index) { reads.add(index); return values.get(index); }
    }

    private static OnlineColumnarGenerateRequest columns(List<?> tags) {
        return OnlineColumnarGenerateRequest.borrowed("col", Jdk8Compat.<String, List<?>>mapOf(),
                Collections.nCopies(tags.size(), "id"), Jdk8Compat.<String, List<?>>mapOf("tags", tags));
    }

    @Test
    public void rowsAndBothColumnarEntriesReadOnlyTheSelectedItemElement() {
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, InitOptions.online("items"));
        Counted<String> a = new Counted<String>(Jdk8Compat.listOf("a", "b", "c"));
        Counted<String> b = new Counted<String>(Jdk8Compat.listOf("x", "y", "z"));
        OnlineGenerateRequest rows = OnlineGenerateRequest.borrowed("row", Jdk8Compat.<String, List<?>>mapOf(),
                Jdk8Compat.<Map<String, List<?>>>listOf(
                        Jdk8Compat.<String, List<?>>mapOf("tags", a),
                        Jdk8Compat.<String, List<?>>mapOf("tags", b)));
        List<Map<String, List<?>>> expected = Jdk8Compat.<Map<String, List<?>>>listOf(
                Jdk8Compat.<String, List<?>>mapOf("head", Jdk8Compat.listOf("c")),
                Jdk8Compat.<String, List<?>>mapOf("head", Jdk8Compat.listOf("z")));
        assertEquals(expected, engine.generate(rows).candidateFeatureValues());
        OnlineColumnarGenerateRequest request = columns(Jdk8Compat.<List<String>>listOf(a, b));
        assertEquals(expected, engine.generateColumnar(request).candidateFeatureValues());
        assertEquals(Jdk8Compat.listOf("c", "z"), engine.generateColumnarResult(request).candidateFeatureColumns().get("head"));
        assertEquals(Jdk8Compat.listOf(2, 2, 2), a.reads);
        assertEquals(a.reads, b.reads);
    }

    @Test
    public void eachCellIsReadOnceAndMissingValuesStayDistinctFromEmptyLists() {
        String config = ""
                + "{\"feature_set_name\":\"length\",\"version\":\"1\",\"features\":[\n"
                + "  {\"name\":\"tags\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\n"
                + "   \"entity_scopes\":[\"ITEM\"],\"dft\":\"missing\"},\n"
                + "  {\"name\":\"n\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"get_seq_length(tags)\",\"dft\":-1}\n"
                + "]}\n";
        for (boolean propagate : Jdk8Compat.listOf(false, true)) {
            FeatureDagEngine engine = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                    .propagateMissingInputs(propagate).build());
            Counted<List<String>> input = new Counted<List<String>>(Arrays.<List<String>>asList(
                    Jdk8Compat.listOf("a", "b"), null, Jdk8Compat.<String>listOf(), null));
            OnlineColumnarGenerateResult result = engine.generateColumnarResult(columns(input));
            GenerateResult rows = engine.generate(OnlineGenerateRequest.borrowed("rows", Jdk8Compat.<String, List<?>>mapOf(),
                    Jdk8Compat.<Map<String, List<?>>>listOf(
                            Jdk8Compat.<String, List<?>>mapOf("tags", Jdk8Compat.listOf("a", "b")),
                            Jdk8Compat.<String, List<?>>mapOf(),
                            Jdk8Compat.<String, List<?>>mapOf("tags", Jdk8Compat.<String>listOf()),
                            Jdk8Compat.<String, List<?>>mapOf())));
            assertEquals(Jdk8Compat.listOf(2, -1, 0, -1), result.candidateFeatureColumns().get("n"));
            assertEquals(rows.candidateFeatureValues(), engine.generateColumnar(columns(
                    Arrays.<List<String>>asList(Jdk8Compat.listOf("a", "b"), null, Jdk8Compat.<String>listOf(), null))).candidateFeatureValues());
            assertEquals(Jdk8Compat.listOf(0, 1, 2, 3), input.reads);
            OnlineColumnarGenerateResult empty = engine.generateColumnarResult(columns(Jdk8Compat.<Object>listOf()));
            assertEquals(Jdk8Compat.<Object>listOf(), empty.candidateFeatureColumns().get("n"));
        }
    }

    @Test
    public void bothOutputsDetachRawSequencesAndTruncatedSlices() {
        FeatureDagEngine engine = FeatureDagEngine.init(OUTPUTS, InitOptions.online("items"));
        List<String> input = new ArrayList<String>(Jdk8Compat.listOf("a", "b", "c"));
        OnlineColumnarGenerateRequest request = columns(Jdk8Compat.<List<String>>listOf(input));
        List<Map<String, List<?>>> rows = engine.generateColumnar(request).candidateFeatureValues();
        Map<String, List<?>> cols = engine.generateColumnarResult(request).candidateFeatureColumns();
        input.clear();
        assertEquals(Jdk8Compat.<String, List<?>>mapOf(
                "full", Jdk8Compat.listOf("a", "b", "c"),
                "pick", Jdk8Compat.listOf("c", "a")), Jdk8Compat.first(rows));
        for (Map.Entry<String, List<?>> entry : Jdk8Compat.first(rows).entrySet()) {
            assertEquals(Jdk8Compat.<List<?>>listOf(entry.getValue()), cols.get(entry.getKey()));
            assertThrows(UnsupportedOperationException.class,
                    ((List<?>) Jdk8Compat.first(cols.get(entry.getKey())))::clear);
        }
    }

    @Test
    public void traceRetainsStableItemValuesAfterTheCallerReusesItsInput() {
        AtomicReference<ExecutionResult> trace = new AtomicReference<ExecutionResult>();
        FeatureDagEngine engine = FeatureDagEngine.init(OUTPUTS, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .runtimeTraceObserver((id, plan, result) -> trace.set(result)).build());
        List<String> input = new ArrayList<String>(Jdk8Compat.listOf("a", "b", "c"));
        engine.generateColumnarResult(columns(Jdk8Compat.<List<String>>listOf(input)));
        ExecutionResult columnTrace = trace.get();
        engine.generate(OnlineGenerateRequest.borrowed("r", Jdk8Compat.<String, List<?>>mapOf(),
                Jdk8Compat.<Map<String, List<?>>>listOf(Jdk8Compat.<String, List<?>>mapOf("tags", input))));
        input.clear();
        for (ExecutionResult execution : Jdk8Compat.listOf(columnTrace, trace.get())) {
            assertEquals(Jdk8Compat.<List<String>>listOf(Jdk8Compat.listOf("a", "b", "c")), execution.feature("full").raw());
            assertEquals(Jdk8Compat.<List<String>>listOf(Jdk8Compat.listOf("c", "a", "c")), execution.feature("pick").raw());
        }
    }

    @Test
    public void extensionsRetainOnlySnapshotsOfBorrowedItemSequences() {
        AtomicReference<List<?>> seen = new AtomicReference<List<?>>();
        AbstractBuiltinOperator inspect = new AbstractBuiltinOperator("inspect_item", 1, 1, true, true) {
            @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
                OperatorInputMetadata input = Jdk8Compat.first(inputs);
                return new OperatorInference(input.outputType(), input.entityScopes(), input.valueShape());
            }
            @Override public Object evaluate(List<Object> args) {
                seen.set((List<?>) Jdk8Compat.first(args));
                return Jdk8Compat.first(args);
            }
        };
        String config = CONFIG.replace("slice_by_indices(tags,", "slice_by_indices(inspect_item(tags),");
        FeatureDagEngine engine = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .addOperatorExtension(inspect).build());
        List<String> tags = new ArrayList<String>(Jdk8Compat.listOf("a", "b", "c"));
        assertEquals(Jdk8Compat.listOf("c"), engine.generateColumnarResult(columns(Jdk8Compat.<List<String>>listOf(tags)))
                .candidateFeatureColumns().get("head"));
        tags.clear();
        assertEquals(Jdk8Compat.listOf("a", "b", "c"), seen.get());
        assertThrows(UnsupportedOperationException.class, seen.get()::clear);
    }

    @Test
    public void invalidSuffixOnlyAffectsThatCandidateAndMatchesOffline() {
        String config = CONFIG.replace("[2,0,2]", "[0,2]");
        FeatureDagEngine online = FeatureDagEngine.init(config, InitOptions.online("item"));
        FeatureDagEngine offline = FeatureDagEngine.init(config, InitOptions.offline("item"));
        List<List<String>> values = Jdk8Compat.<List<String>>listOf(
                Jdk8Compat.listOf("a", "b", "c"),
                Jdk8Compat.listOf("short"),
                Jdk8Compat.listOf("x", "y", "z"));
        List<?> result = online.generateColumnarResult(columns(values)).candidateFeatureColumns().get("head");
        assertEquals(Jdk8Compat.listOf("a", "none", "x"), result);
        for (int i = 0; i < values.size(); i++) {
            OfflineGenerateRequest row = new OfflineGenerateRequest("row",
                    Jdk8Compat.<String, List<?>>mapOf("tags", values.get(i)));
            assertEquals(Jdk8Compat.<Object>listOf(result.get(i)), offline.generate(row).featureValues().get("head"));
        }
    }

    @Test
    public void sequentialColumnsAndCellsAvoidRepeatedIndexedReads() {
        LinkedList<String> tags = new LinkedList<String>(Jdk8Compat.listOf("a", "b", "c")) {
            @Override public String get(int index) { throw new AssertionError("indexed cell"); }
        };
        LinkedList<List<String>> column = new LinkedList<List<String>>(Jdk8Compat.<List<String>>listOf(tags)) {
            @Override public List<String> get(int index) { throw new AssertionError("indexed column"); }
        };
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, InitOptions.online("items"));
        assertEquals(Jdk8Compat.listOf("c"), engine.generateColumnarResult(columns(column)).candidateFeatureColumns().get("head"));
    }
}
