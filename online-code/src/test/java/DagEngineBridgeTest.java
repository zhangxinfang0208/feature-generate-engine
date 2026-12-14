import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.config.FeatureConfigLoader;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class DagEngineBridgeTest {
    // 三条独立匿名链可以融合；positions 是需要保留完整下标的具名输出。
    private static final String MODEL = """
            {"feature_set_name":"online-bridge","version":"2","features":[
              {"name":"history","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"apps","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"tags","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"times","definition_type":"BASE","type":"INT","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"other","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"key","definition_type":"BASE","type":"STRING","entity_scopes":["ITEM"],"dft":"missing"},
              {"name":"amount","definition_type":"BASE","type":"BIGINT","entity_scopes":["ITEM"],"dft":0,"missing_value":-1},
              {"name":"count","store_name":"cnt","definition_type":"DERIVED","type":"INT","dft":-1,
               "expression":"get_seq_length(find_indices(history,key))"},
              {"name":"seen","store_name":"hit","definition_type":"DERIVED","type":"INT","dft":-2,
               "expression":"min(get_seq_length(find_indices(apps,key)),1)"},
              {"name":"at","store_name":"time","definition_type":"DERIVED","type":"INT","dft":-3,
               "expression":"first_element(slice_by_indices(times,find_indices(tags,key)))"},
              {"name":"positions","store_name":"indices","definition_type":"DERIVED","type":"INT","dft":-4,
               "expression":"find_indices(other,key)"},
              {"name":"price","store_name":"bid","definition_type":"DERIVED","type":"BIGINT","dft":-5,
               "expression":"amount"},
              {"name":"shared","store_name":"size","definition_type":"DERIVED","type":"INT","dft":-6,
               "expression":"get_seq_length(other)"}
            ]}
            """;
    private static final Map<String, String> KEYS = Map.of("history", "raw_history", "key", "raw_key", "amount", "raw_price");
    private static final Map<String, String> TYPES = Map.of("history", "STRING", "apps", "STRING",
            "tags", "STRING", "other", "STRING", "times", "INT", "key", "STRING", "amount", "BIGINT");
    private static final List<String> IDS = List.of(" b ", "absent", "a", "z", "a");
    private final DagEngineBridge bridge = new DagEngineBridge();

    private DagEngineBridge.PreparedPlan prepare(boolean propagate, boolean fusion) {
        var options = InitOptions.builder().environment(ExecutionEnvironment.ONLINE).planId("ads-online")
                .propagateMissingInputs(propagate).fusionEnabled(fusion).build();
        return bridge.prepare(MODEL, options, KEYS, Map.of(), TYPES, Map.of("amount", "42"), "^");
    }

    private static Map<String, Object> shared() {
        return new HashMap<>(Map.of("raw_history", "A^B^A", "apps", List.of("A", "C"), "tags", "A^B",
                "times", List.of(10, 20), "other", "A^B^A", "untouched", true));
    }

    private static Map<String, Map<String, Object>> rows() {
        Map<String, Map<String, Object>> rows = new HashMap<>();
        rows.put(" b ", new HashMap<>(Map.of("raw_key", "B", "raw_price", "7")));
        rows.put("a", new HashMap<>(Map.of("raw_key", "A", "raw_price", 0L)));
        rows.put("z", new HashMap<>(Map.of("raw_key", "Z", "raw_price", "8")));
        return rows;
    }

    @Test
    public void switchesAreIndependentAndAllLayoutsMatchIncludingWriteBack() {
        for (boolean propagate : List.of(false, true)) {
            for (boolean fusion : List.of(false, true)) {
                var plan = prepare(propagate, fusion);
                String physical = plan.getEngine().describePhysicalPlan();
                assertEquals(fusion, physical.contains("matchMode=FREQUENCY"));
                assertEquals(fusion, physical.contains("matchMode=PRESENCE"));
                assertEquals(fusion, physical.contains("SPECIALIZED/sequence-first-match"));
                assertEquals("ads-online", plan.getEngine().planId());
                assertEquals(5, plan.getSharedInputCount());
                assertEquals(2, plan.getCandidateInputCount());
                assertEquals(6, plan.getOutputCount());

                var user = shared();
                var items = rows();
                var outcome = bridge.generateAndMerge("row", user, items, IDS, plan, false);
                assertSame(user, outcome.getUserFeatures());
                assertSame(items, outcome.getItemFeatures());
                assertEquals(3, user.get("size"));
                assertEquals(true, user.get("untouched"));
                assertEquals(List.of(0, 2), items.get("a").get("indices"));
                assertEquals(List.of(1), items.get(" b ").get("indices"));
                assertEquals(0, items.get("z").get("cnt"));
                assertEquals(2, items.get("a").get("cnt"));
                assertEquals(10, items.get("a").get("time"));
                assertEquals(1, items.get("a").get("hit"));
                assertEquals(0, items.get(" b ").get("hit"));
                assertEquals(propagate ? -1 : 0, items.get("absent").get("cnt"));
                assertEquals(propagate ? -5L : 0L, items.get("absent").get("bid"));
                if (propagate) {
                    assertEquals(-2, items.get("absent").get("hit"));
                    assertEquals(-3, items.get("absent").get("time"));
                    assertEquals(List.of(-4), items.get("absent").get("indices"));
                    assertEquals(List.of(), items.get("z").get("indices"));
                }

                var converted = bridge.generateAndMerge("converted", shared(), rows(), IDS, plan, true);
                assertEquals(items, converted.getItemFeatures());
                assertEquals(user, converted.getUserFeatures());
                Map<String, List<?>> columns = new HashMap<>();
                columns.put("raw_key", Arrays.asList("B", null, "A", "Z", "A"));
                columns.put("raw_price", Arrays.asList("7", null, 0L, "8", 0L));
                var columnUser = shared();
                bridge.generateColumnsInPlace("native", columnUser, columns, IDS, plan);
                assertEquals(user, columnUser);
                for (String name : List.of("cnt", "hit", "time", "indices", "bid")) {
                    assertEquals(name, IDS.stream().map(id -> items.get(id).get(name)).toList(), columns.get(name));
                }
                assertFalse(columns.containsKey("count"));
                assertEquals("7", columns.get("raw_price").getFirst());
            }
        }
    }

    @Test
    public void columnsPreserveDuplicateIdPositionsAndBorrowOnlyUnchangedValues() {
        var plan = prepare(true, true);
        var ids = new LinkedList<>(List.of("x", "x", "x", "y"));
        List<String> keys = new ArrayList<>(Arrays.asList("A", "B", null, "Z"));
        List<String> prices = new LinkedList<>(Arrays.asList("1.0", "-1", null, "0"));
        var request = bridge.fromColumns("x", shared(), Map.of("raw_key", keys, "raw_price", prices), ids, plan);
        assertSame(keys, request.candidateColumns().get("key"));
        assertEquals(Arrays.asList(1L, null, null, 0L), request.candidateColumns().get("amount"));
        assertEquals("-1", prices.get(1));
        var result = plan.getEngine().generateColumnarResult(request);
        var target = new HashMap<String, List<?>>();
        bridge.mergeColumnarResultInPlace(result, shared(), target, ids, plan);
        keys.clear();
        ids.clear();
        assertEquals(List.of("x", "x", "x", "y"), result.candidateIds());
        assertSame(result.candidateFeatureColumns().get("indices"), target.get("indices"));
        assertEquals(List.of(2, 1, -1, 0), target.get("cnt"));
        assertEquals(List.of(1L, -5L, -5L, 0L), target.get("bid"));
        assertEquals(List.of(List.of(0, 2), List.of(1), List.of(-4), List.of()), target.get("indices"));
    }

    @Test
    public void missingSharedHistoryAndEmptyHistoryHaveDifferentMeaningAfterFusion() {
        var plan = prepare(true, true);
        for (boolean columnar : List.of(false, true)) {
            var user = shared();
            user.remove("raw_history");
            user.put("apps", List.of());
            var merged = bridge.generateAndMerge("shared", user, rows(), IDS, plan, columnar).getItemFeatures();
            assertEquals(-1, merged.get("a").get("cnt"));
            assertEquals(0, merged.get("a").get("hit"));
            assertEquals(10, merged.get("a").get("time"));
            assertEquals(-2, merged.get("absent").get("hit"));
        }
        Map<String, List<?>> missing = new HashMap<>(Map.of("raw_key", List.of("missing", "", List.of())));
        assertTrue(bridge.fromColumns("empty", shared(), missing, IDS.subList(0, 3), plan).candidateColumns().isEmpty());
        bridge.generateColumnsInPlace("empty", shared(), missing, IDS.subList(0, 3), plan);
        assertEquals(List.of(-1, -1, -1), missing.get("cnt"));
    }

    @Test
    public void legacyPrepareRetainsConversionRulesAndModelReloadKeepsPreviousPlan() {
        var options = InitOptions.online("legacy");
        var legacy = bridge.prepare(FeatureDagEngine.init(MODEL, options), FeatureConfigLoader.load(MODEL),
                options, KEYS, Map.of("history", "|"), TYPES, Map.of("amount", "42"));
        var current = prepare(true, true);
        var user = shared();
        user.put("raw_history", "A||B|A");
        var items = rows();
        items.get("a").put("raw_price", "bad");
        var row = bridge.toOnlineRequest("old", user, items, List.of("a"), legacy);
        var column = bridge.toOnlineColumnarRequest("old", user, items, List.of("a"), legacy);
        assertEquals(List.of("A", "B", "A"), row.sharedValues().get("history"));
        assertEquals(List.of(42L), column.candidateColumns().get("amount"));
        assertEquals(legacy.getEngine().generate(row).candidateFeatureValues(),
                legacy.getEngine().generateColumnar(column).candidateFeatureValues());
        assertThrows(IllegalArgumentException.class,
                () -> bridge.toOnlineRequest("strict", user, items, List.of("a"), current));
        assertThrows(IllegalArgumentException.class,
                () -> bridge.fromColumns("strict", user, Map.of("raw_price", List.of("bad")), List.of("a"), current));
        assertEquals(42L, bridge.generateAndMerge("old", user, items, List.of("a"), legacy, true)
                .getItemFeatures().get("a").get("bid"));
    }

    @Test
    public void nativeColumnsKeepSequenceCellsAndSharedOnlyAndZeroCandidateLayouts() {
        String model = """
                {"feature_set_name":"sequences","version":"1","features":[
                  {"name":"other","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE",
                   "entity_scopes":["USER"],"list_separator":"|"},
                  {"name":"positions","store_name":"indices","definition_type":"DERIVED","type":"STRING",
                   "dft":"missing","expression":"other"}
                ]}
                """;
        var options = InitOptions.builder().environment(ExecutionEnvironment.ONLINE).propagateMissingInputs(true)
                .fusionEnabled(true).targetFeatures(Set.of("positions"))
                .rawFeatureScopes(Map.of("other", Set.of(EntityScope.ITEM))).build();
        var plan = bridge.prepare(model, options, Map.of(), Map.of(), Map.of(), Map.of(), ";");
        Map<String, List<?>> items = new HashMap<>(Map.of("other", Arrays.asList("a|b", List.of("x"), List.of(), null)));
        bridge.generateColumnsInPlace("seq", new HashMap<>(), items, List.of("b", "b", "x", "z"), plan);
        assertEquals(List.of(List.of("a", "b"), List.of("x"), List.of(), List.of("missing")), items.get("indices"));
        items.clear();
        bridge.generateColumnsInPlace("zero", new HashMap<>(), items, List.of(), plan);
        assertEquals(List.of(), items.get("indices"));
        var sharedOnly = bridge.prepare(MODEL, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .targetFeatures(Set.of("shared")).propagateMissingInputs(true).build(), KEYS, Map.of(), Map.of(), Map.of(), "^");
        var user = shared();
        items.clear();
        bridge.generateColumnsInPlace("shared", user, items, IDS, sharedOnly);
        assertTrue(items.isEmpty());
        assertEquals(3, user.get("size"));
    }

    @Test
    public void rejectMisalignedInputsAndOutputsBeforeAnyWrite() {
        var plan = prepare(true, true);
        var user = shared();
        var items = rows();
        var ids = List.of("a", "z");
        assertThrows(IllegalArgumentException.class,
                () -> bridge.fromColumns("bad", user, Map.of("unused", List.of("x")), ids, plan));
        assertThrows(IllegalArgumentException.class,
                () -> bridge.fromColumns("blank", user, Map.of(), List.of("a", " "), plan));
        var result = plan.getEngine().generateColumnarResult(bridge.toOnlineColumnarRequest("r", user, items, ids, plan));
        Map<String, List<?>> columns = new HashMap<>();
        assertThrows(IllegalStateException.class,
                () -> bridge.mergeColumnarResultInPlace(result, user, columns, List.of("z", "a"), plan));
        assertTrue(columns.isEmpty());
        var bad = new GenerateResult("r", Map.of("size", List.of(3)),
                List.of(Map.of("cnt", List.of(1)), Map.of("cnt", List.of(1, 2))));
        assertThrows(IllegalStateException.class, () -> bridge.mergeResultInPlace(bad, user, items, ids, plan));
        assertEquals(shared(), user);
        assertEquals(rows(), items);
    }
}
