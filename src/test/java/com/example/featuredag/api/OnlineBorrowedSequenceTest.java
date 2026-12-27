package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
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
    private static final String CONFIG = "{\"feature_set_name\":\"borrow\",\"version\":\"1\",\"features\":[\n"
            + "  {\"name\":\"s\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"n\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"get_seq_length(s)\"},\n"
            + "  {\"name\":\"head\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\n"
            + "   \"expression\":\"first_element(slice_by_indices(s,[2,0,2]))\"}\n"
            + "]}\n";
    private static final String OUTPUT_CONFIG = "{\"feature_set_name\":\"export\",\"version\":\"1\",\"features\":[\n"
            + "  {\"name\":\"s\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"full\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\"expression\":\"s\",\"value_shape\":\"SEQUENCE\"},\n"
            + "  {\"name\":\"slice\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\n"
            + "   \"expression\":\"slice_by_indices(s,[2,0,2])\",\"seq_max_length\":2}\n"
            + "]}\n";

    private static final class Counted extends AbstractList<String> implements RandomAccess {
        private final List<String> values = new ArrayList<String>(Jdk8Compat.listOf("a", "b", "c", "d"));
        private final List<Integer> reads = new ArrayList<Integer>();
        @Override public String get(int i) { reads.add(i); return values.get(i); }
        @Override public int size() { return values.size(); }
    }

    @Test
    public void borrowedRowAndColumnInputsOnlyReadTheSelectedElement() {
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, InitOptions.online("borrow"));
        Counted values = new Counted();
        Map<String, List<?>> shared = Jdk8Compat.<String, List<?>>mapOf("s", values);
        Map<String, List<?>> expected = Jdk8Compat.<String, List<?>>mapOf(
                "n", Jdk8Compat.listOf(4), "head", Jdk8Compat.listOf("c"));
        OnlineGenerateRequest row = OnlineGenerateRequest.borrowed(
                "r", shared, Jdk8Compat.<Map<String, List<?>>>listOf(Jdk8Compat.<String, List<?>>mapOf()));
        assertEquals(expected, engine.generate(row).featureValues());
        assertEquals(Jdk8Compat.listOf(2), values.reads);
        OnlineColumnarGenerateRequest columns = OnlineColumnarGenerateRequest.borrowed(
                "c", shared, Jdk8Compat.listOf("id"), Jdk8Compat.<String, List<?>>mapOf());
        assertEquals(expected, engine.generateColumnar(columns).featureValues());
        assertEquals(expected, engine.generateColumnarResult(columns).sharedFeatureValues());
        assertEquals(Jdk8Compat.listOf(2, 2, 2), values.reads);
    }

    @Test
    public void borrowedSelectionsAndFullSequencesAreDetachedAtThePublicOutput() {
        FeatureDagEngine engine = FeatureDagEngine.init(OUTPUT_CONFIG, InitOptions.online("export"));
        List<String> input = new ArrayList<String>(Jdk8Compat.listOf("a", "b", "c"));
        OnlineGenerateRequest row = OnlineGenerateRequest.borrowed(
                "r", Jdk8Compat.<String, List<?>>mapOf("s", input), Jdk8Compat.<Map<String, List<?>>>listOf());
        Map<String, List<?>> result = engine.generate(row).featureValues();
        input.clear();
        assertEquals(Jdk8Compat.listOf("a", "b", "c"), result.get("full"));
        assertEquals(Jdk8Compat.listOf("c", "a"), result.get("slice"));
        assertThrows(UnsupportedOperationException.class, result.get("slice")::clear);
    }

    @Test
    public void sharedSnapshotAndRawTraceStayValidAfterInputReuse() {
        AtomicReference<ExecutionResult> trace = new AtomicReference<ExecutionResult>();
        FeatureDagEngine engine = FeatureDagEngine.init(OUTPUT_CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                        .runtimeTraceObserver((id, plan, r) -> trace.set(r)).build());
        Counted values = new Counted();
        OnlineGenerateRequest snapshot = new OnlineGenerateRequest(
                "snapshot", Jdk8Compat.<String, List<?>>mapOf("s", values), Jdk8Compat.<Map<String, List<?>>>listOf());
        engine.generate(OnlineGenerateRequest.borrowed(
                "r", Jdk8Compat.<String, List<?>>mapOf("s", values), Jdk8Compat.<Map<String, List<?>>>listOf()));
        Object internal = trace.get().feature("slice").raw();
        values.values.clear();
        assertEquals(Jdk8Compat.listOf("c", "a", "c"), internal);
        assertEquals(Jdk8Compat.listOf("c", "a"), engine.generate(snapshot).featureValues().get("slice"));
    }

    @Test
    public void copyingABorrowedSliceDetachesItsBackingList() {
        List<String> values = new ArrayList<String>(Jdk8Compat.listOf("a", "b", "c"));
        SequenceList<String> base = SequenceList.borrowed(values);
        SequenceList<String> selected = base.select(null, 2, i -> 2 - i);
        assertThrows(UnsupportedOperationException.class, () -> base.set(0, "other"));
        ListSequenceValue handle = new ListSequenceValue("snapshot", selected);
        OnlineGenerateRequest request = new OnlineGenerateRequest(
                "r",
                Jdk8Compat.<String, List<?>>mapOf("s", base, "picked", selected),
                Jdk8Compat.<Map<String, List<?>>>listOf());
        values.clear();
        assertEquals(Jdk8Compat.listOf("a", "b", "c"), request.sharedValues().get("s"));
        assertEquals(Jdk8Compat.listOf("c", "b"), request.sharedValues().get("picked"));
        assertEquals(Jdk8Compat.listOf("c", "b"), handle.values());
    }

    @Test
    public void extensionsCannotKeepAnAliasToTheSharedList() {
        AtomicReference<List<?>> seen = new AtomicReference<List<?>>();
        AbstractBuiltinOperator extension = new AbstractBuiltinOperator("inspect", 1, 1, true, true) {
            @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
                OperatorInputMetadata input = Jdk8Compat.first(inputs);
                return new OperatorInference(input.outputType(), input.entityScopes(), input.valueShape());
            }
            @Override public Object evaluate(List<Object> arguments) {
                seen.set((List<?>) Jdk8Compat.first(arguments));
                return Jdk8Compat.first(arguments);
            }
        };
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG.replace("get_seq_length(s)", "get_seq_length(inspect(s))"),
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).addOperatorExtension(extension).build());
        Counted input = new Counted();
        engine.generate(OnlineGenerateRequest.borrowed(
                "r", Jdk8Compat.<String, List<?>>mapOf("s", input), Jdk8Compat.<Map<String, List<?>>>listOf()));
        input.values.clear();
        assertEquals(Jdk8Compat.listOf("a", "b", "c", "d"), seen.get());
        assertThrows(UnsupportedOperationException.class, seen.get()::clear);
    }

    @Test
    public void sequentialListsAvoidIndexedAccessOnTheCallerCollection() {
        List<String> values = new LinkedList<String>(Jdk8Compat.listOf("a", "b", "c")) {
            @Override public String get(int index) { throw new AssertionError("indexed linked list"); }
        };
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, InitOptions.online("linked"));
        OnlineGenerateRequest request = OnlineGenerateRequest.borrowed(
                "r", Jdk8Compat.<String, List<?>>mapOf("s", values), Jdk8Compat.<Map<String, List<?>>>listOf());
        assertEquals(Jdk8Compat.listOf("c"), engine.generate(request).featureValues().get("head"));
    }
}
