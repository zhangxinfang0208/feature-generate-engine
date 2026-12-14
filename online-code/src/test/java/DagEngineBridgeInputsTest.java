import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineColumnarGenerateRequest;
import com.example.featuredag.config.FeatureConfigLoader;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.builtin.AbstractBuiltinOperator;
import com.example.featuredag.operator.builtin.FindIndicesOperator;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class DagEngineBridgeInputsTest {
    private static final String CONFIG = """
            {"feature_set_name":"bridge-columns","version":"1","features":[
              {"name":"history","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"],"dft":"missing"},
              {"name":"timestamp","definition_type":"BASE","type":"DOUBLE","entity_scopes":["SCENE"],"dft":0},
              {"name":"key","definition_type":"BASE","type":"STRING","entity_scopes":["ITEM"],"dft":"missing"},
              {"name":"tags","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["ITEM"],"dft":"missing"},
              {"name":"amount","definition_type":"BASE","type":"BIGINT","entity_scopes":["ITEM"],"dft":0,"missing_value":-1,"invalid_input_as_missing":true},
              {"name":"label","definition_type":"BASE","type":"STRING","entity_scopes":["ITEM"],"dft":"missing"},
              {"name":"idx","definition_type":"DERIVED","type":"INT","value_shape":"SEQUENCE","expression":"find_indices(history,key)","dft":-9,"seq_max_length":2},
              {"name":"named","definition_type":"DERIVED","type":"INT","expression":"min(get_seq_length(idx),1)","dft":-2},
              {"name":"tags_out","definition_type":"DERIVED","type":"STRING","value_shape":"SEQUENCE","expression":"tags","dft":"missing"},
              {"name":"amount_out","definition_type":"DERIVED","type":"BIGINT","expression":"amount","dft":-8},
              {"name":"label_out","definition_type":"DERIVED","type":"STRING","expression":"label","dft":"fallback"},
              {"name":"time_out","definition_type":"DERIVED","type":"DOUBLE","expression":"timestamp","dft":-1}
            ]}
            """;
    private static final Map<String, String> FIELDS = Map.of(
            "history", "raw_history", "key", "raw_key", "timestamp", "raw_ts", "label", " ");

    private static InitOptions.Builder options() {
        return InitOptions.builder().environment(ExecutionEnvironment.ONLINE).propagateMissingInputs(true);
    }

    private static DagEngineBridgeInputs bridge(String config, FeatureDagEngine engine, String separator) {
        return new DagEngineBridgeInputs(FeatureConfigLoader.load(config), engine, FIELDS, separator);
    }

    private static OnlineColumnarGenerateRequest assertEquivalent(FeatureDagEngine engine,
            DagEngineBridgeInputs bridge, Map<String, Object> shared,
            Map<String, Map<String, Object>> items, List<String> ids) {
        var rows = engine.generate(bridge.toOnlineRequest("rows", shared, items, ids));
        var request = bridge.toOnlineColumnarRequest("columns", shared, items, ids);
        var columns = engine.generateColumnar(request);
        assertEquals(rows.featureValues(), columns.featureValues());
        assertEquals(rows.candidateFeatureValues(), columns.candidateFeatureValues());
        assertEquals(ids, request.candidateIds());
        return request;
    }

    @Test
    public void columnLayoutAndBothOutputsMatchRowsWithMissingAndRepeatedCandidates() {
        var engine = FeatureDagEngine.init(CONFIG, options().build());
        var bridge = bridge(CONFIG, engine, "^");
        var ids = List.of(" item-b ", "absent", "item-a", "item-a");
        Map<String, Object> shared = Map.of("raw_history", "A^B^A", "raw_ts", "1.795884584E9");
        Map<String, Map<String, Object>> items = Map.of(
                " item-b ", Map.of("raw_key", "B", "tags", "x^y", "amount", "1.0", "label", "x^y"),
                "item-a", Map.of("raw_key", "A", "tags", List.of(), "amount", 0, "label", ""));
        var request = assertEquivalent(engine, bridge, shared, items, ids);
        var columns = request.candidateColumns();
        assertEquals(Arrays.asList("B", null, "A", "A"), columns.get("key"));
        assertEquals(Arrays.asList(1L, null, 0L, 0L), columns.get("amount"));
        assertEquals(Arrays.asList(List.of("x", "y"), null, List.of(), List.of()), columns.get("tags"));
        assertEquals(Arrays.asList("x^y", null, null, null), columns.get("label"));
        assertEquals(List.of(1.795884584E9), request.sharedValues().get("timestamp"));
        var result = engine.generateColumnarResult(request);
        assertEquals(ids, result.candidateIds());
        assertEquals(List.of(List.of(1), List.of(-9), List.of(0, 2), List.of(0, 2)),
                result.candidateFeatureColumns().get("idx"));
        assertEquals(List.of(1, -2, 1, 1), result.candidateFeatureColumns().get("named"));
        assertEquals(List.of(List.of("x", "y"), List.of("missing"), List.of(), List.of()),
                result.candidateFeatureColumns().get("tags_out"));
        assertEquals(List.of(1L, -8L, 0L, 0L), result.candidateFeatureColumns().get("amount_out"));
    }

    @Test
    public void missingColumnsAndMissingSharedInputsSkipKernelCalls() {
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
        String config = CONFIG.replace("find_indices", "counted_find");
        var engine = FeatureDagEngine.init(config, options().addOperatorExtension(counting).build());
        var bridge = bridge(config, engine, "^");
        var ids = List.of("a", "missing", "b");
        Map<String, Map<String, Object>> items = Map.of(
                "a", Map.of("raw_key", "A"), "b", Map.of("raw_key", "Z"));
        var allMissing = bridge.toOnlineColumnarRequest("all", null, items, ids);
        assertEquals(List.of(-2, -2, -2),
                engine.generateColumnarResult(allMissing).candidateFeatureColumns().get("named"));
        assertEquals(0, calls.get());
        var partial = bridge.toOnlineColumnarRequest("partial", Map.of("raw_history", "A"), items, ids);
        assertEquals(List.of(1, -2, 0),
                engine.generateColumnarResult(partial).candidateFeatureColumns().get("named"));
        assertEquals(2, calls.get());
        var absent = bridge.toOnlineColumnarRequest("absent", Map.of("raw_history", "A"), null, ids);
        assertTrue(absent.candidateColumns().isEmpty());
        assertEquals(List.of(-2, -2, -2),
                engine.generateColumnarResult(absent).candidateFeatureColumns().get("named"));
        assertEquals(2, calls.get());
    }

    @Test
    public void missingMarkersAndInvalidNumbersDoNotBecomeDefaultsInInputColumns() {
        var engine = FeatureDagEngine.init(CONFIG, options().build());
        var bridge = bridge(CONFIG, engine, "^");
        var ids = List.of("empty", "marker", "empty-list", "null", "invalid", "zero");
        Map<String, Object> nullRow = new HashMap<>();
        nullRow.put("raw_key", null);
        nullRow.put("amount", null);
        Map<String, Map<String, Object>> items = new HashMap<>();
        items.put("empty", Map.of("raw_key", "", "amount", ""));
        items.put("marker", Map.of("raw_key", "missing", "amount", -1L));
        items.put("empty-list", Map.of("raw_key", List.of(), "amount", List.of()));
        items.put("null", nullRow);
        items.put("invalid", Map.of("amount", "bad-number"));
        items.put("zero", Map.of("amount", "0.0"));
        var request = assertEquivalent(engine, bridge, Map.of("raw_history", "A"), items, ids);
        assertFalse(request.candidateColumns().containsKey("key"));
        assertEquals(Arrays.asList(null, null, null, null, null, 0L), request.candidateColumns().get("amount"));
        assertEquals(List.of(-8L, -8L, -8L, -8L, -8L, 0L),
                engine.generateColumnarResult(request).candidateFeatureColumns().get("amount_out"));
    }

    @Test
    public void scalarAndSequenceShapesComeFromModelIncludingImplicitShapes() {
        String config = """
                {"feature_set_name":"shapes","version":"1","features":[
                  {"name":"implicit","definition_type":"BASE","type":"INT","seq_max_length":3,"entity_scopes":["ITEM"]},
                  {"name":"one","definition_type":"BASE","type":"BIGINT","value_shape":"SEQUENCE","seq_max_length":1,"entity_scopes":["ITEM"]},
                  {"name":"scalar","definition_type":"BASE","type":"STRING","value_shape":"SCALAR","seq_max_length":4,"entity_scopes":["ITEM"]},
                  {"name":"vector","definition_type":"BASE","type":"INT","value_shape":"VECTOR","entity_scopes":["ITEM"]},
                  {"name":"events","definition_type":"BASE","type":"EVENT_SEQUENCE","entity_scopes":["ITEM"]},
                  {"name":"implicit_out","definition_type":"DERIVED","type":"INT","expression":"implicit"},
                  {"name":"one_out","definition_type":"DERIVED","type":"BIGINT","expression":"one"},
                  {"name":"scalar_out","definition_type":"DERIVED","type":"STRING","expression":"scalar"},
                  {"name":"vector_out","definition_type":"DERIVED","type":"INT","expression":"vector"},
                  {"name":"events_out","definition_type":"DERIVED","type":"EVENT_SEQUENCE","expression":"events"}
                ]}
                """;
        var engine = FeatureDagEngine.init(config, options().build());
        var bridge = bridge(config, engine, "^");
        List<Map<String, Object>> events = List.of(Map.of("id", 7, "tags", List.of("hot")));
        Map<String, Map<String, Object>> items = Map.of("a", Map.of(
                "implicit", new int[]{1, 2, 3}, "one", List.of("4.0"), "scalar", "a^b",
                "vector", List.of(5, 6), "events", events));
        var request = assertEquivalent(engine, bridge, Map.of(), items, List.of("a"));
        assertEquals(List.of(List.of(1, 2, 3)), request.candidateColumns().get("implicit"));
        assertEquals(List.of(List.of(4L)), request.candidateColumns().get("one"));
        assertEquals(List.of("a^b"), request.candidateColumns().get("scalar"));
        assertEquals(List.of(List.of(5, 6)), request.candidateColumns().get("vector"));
        assertEquals(List.of(events), request.candidateColumns().get("events"));
    }

    @Test
    public void fieldSeparatorsOverrideDefaultAndPreserveEmptyTokenPositions() {
        String config = CONFIG.replace("\"name\":\"tags\"", "\"name\":\"tags\",\"list_separator\":\"|\"");
        var engine = FeatureDagEngine.init(config, options().build());
        var bridge = bridge(config, engine, ";");
        Map<String, Map<String, Object>> items = Map.of("a", Map.of("raw_key", "A", "tags", "x||z"));
        var request = assertEquivalent(engine, bridge, Map.of("raw_history", "A;B;A"), items, List.of("a"));
        assertEquals(List.of("A", "B", "A"), request.sharedValues().get("history"));
        assertEquals(List.of(List.of("x", "", "z")), request.candidateColumns().get("tags"));
        String aliasConfig = CONFIG.replace("\"name\":\"tags\"", "\"name\":\"tags\",\"sequence_sep\":\"|\"");
        var aliasEngine = FeatureDagEngine.init(aliasConfig, options().build());
        assertEquivalent(aliasEngine, bridge(aliasConfig, aliasEngine, ";"),
                Map.of("raw_history", "A;B;A"), items, List.of("a"));
    }

    @Test
    public void strictNumericErrorsAndInvalidScalarCardinalityAreRejectedByBothEntries() {
        String config = CONFIG.replace("\"invalid_input_as_missing\":true", "\"invalid_input_as_missing\":false");
        var engine = FeatureDagEngine.init(config, options().build());
        var bridge = bridge(config, engine, "^");
        for (Object amount : List.of("1.5", "9223372036854775808", "bad", List.of(1, 2))) {
            Map<String, Map<String, Object>> items = Map.of("a", Map.of("amount", amount));
            var rowError = assertThrows(IllegalArgumentException.class,
                    () -> bridge.toOnlineRequest("rows", Map.of(), items, List.of("a")));
            var columnError = assertThrows(IllegalArgumentException.class,
                    () -> bridge.toOnlineColumnarRequest("columns", Map.of(), items, List.of("a")));
            assertEquals(rowError.getMessage(), columnError.getMessage());
            assertTrue(columnError.getMessage(), columnError.getMessage().contains("amount"));
        }
    }

    @Test
    public void emptyCandidatesAndSharedOnlyPlansKeepTheirLayout() {
        var engine = FeatureDagEngine.init(CONFIG, options().build());
        var bridge = bridge(CONFIG, engine, "^");
        var empty = assertEquivalent(engine, bridge, Map.of("raw_ts", 2.5), null, List.of());
        assertTrue(empty.candidateColumns().isEmpty());
        assertTrue(engine.generateColumnarResult(empty).candidateFeatureColumns().get("idx").isEmpty());
        var sharedOnly = FeatureDagEngine.init(CONFIG, options().targetFeatures(Set.of("time_out")).build());
        var request = assertEquivalent(sharedOnly, bridge(CONFIG, sharedOnly, "^"),
                Map.of("raw_ts", 2.5), null, List.of("b", "a"));
        assertTrue(request.candidateColumns().isEmpty());
        assertEquals(2, request.candidateCount());
        assertEquals(List.of(2.5), sharedOnly.generateColumnar(request).featureValues().get("time_out"));
    }

    @Test
    public void validatesCandidateIdsEvenForSharedOnlyPlans() {
        var engine = FeatureDagEngine.init(CONFIG, options().targetFeatures(Set.of("time_out")).build());
        var bridge = bridge(CONFIG, engine, "^");
        for (String invalid : Arrays.asList(null, "", " \t")) {
            var ids = Arrays.asList("ok", invalid);
            var rowError = assertThrows(IllegalArgumentException.class,
                    () -> bridge.toOnlineRequest("rows", null, null, ids));
            var columnError = assertThrows(IllegalArgumentException.class,
                    () -> bridge.toOnlineColumnarRequest("columns", null, null, ids));
            assertEquals(rowError.getMessage(), columnError.getMessage());
            assertTrue(columnError.getMessage().contains("index 1"));
        }
    }

    @Test
    public void disabledPropagationRetainsLegacyScalarSourceDefaults() {
        var engine = FeatureDagEngine.init(CONFIG, options().propagateMissingInputs(false)
                .targetFeatures(Set.of("amount_out", "label_out", "time_out")).build());
        var request = assertEquivalent(engine, bridge(CONFIG, engine, "^"), null, null, List.of("a", "b"));
        assertTrue(request.candidateColumns().isEmpty());
        assertEquals(List.of(0L, 0L),
                engine.generateColumnarResult(request).candidateFeatureColumns().get("amount_out"));
    }

    @Test
    public void borrowedInputsKeepSequenceIdentityAndReturnedValuesAreDetached() {
        var engine = FeatureDagEngine.init(CONFIG, options().build());
        var bridge = bridge(CONFIG, engine, "^");
        List<String> tags = new ArrayList<>(List.of("x", "y"));
        List<String> history = new ArrayList<>(List.of("A", "B", "A"));
        List<String> ids = new ArrayList<>(List.of("a"));
        Map<String, Map<String, Object>> items = Map.of("a", Map.of("raw_key", "A", "tags", tags));
        var first = bridge.toOnlineColumnarRequest("first", Map.of("raw_history", history), items, ids);
        assertSame(tags, first.candidateColumns().get("tags").getFirst());
        assertSame(history, first.sharedValues().get("history"));
        var firstResult = engine.generateColumnarResult(first);
        var second = bridge.toOnlineColumnarRequest("second", Map.of(), null, List.of("other"));
        assertTrue(second.candidateColumns().isEmpty());
        assertEquals(List.of(List.of(0, 2)), firstResult.candidateFeatureColumns().get("idx"));
        // 调用结束后才能复用借用输入；此前已返回的结果及候选 ID 快照必须保持不变。
        tags.clear();
        history.clear();
        ids.clear();
        assertEquals(List.of("a"), first.candidateIds());
        assertEquals(List.of(List.of("x", "y")), firstResult.candidateFeatureColumns().get("tags_out"));
    }
}
