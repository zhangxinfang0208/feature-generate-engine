package com.example.featuredag.api;

import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.RandomAccess;

import static org.junit.Assert.*;

public class SequenceFirstMatchFusionTest {
    private static final String PLAN = "executor=SPECIALIZED/sequence-first-match ";
    private static final String CONFIG = """
            {"feature_set_name":"lookup","version":"1","features":[
              {"name":"tags","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"times","definition_type":"BASE","type":"INT","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"key","definition_type":"BASE","type":"STRING","entity_scopes":["ITEM"]},
              {"name":"time","definition_type":"DERIVED","type":"INT","dft":-1,
               "expression":"first_element(slice_by_indices(times,find_indices(tags,key)))"}
            ]}
            """;
    private static final List<Map<String, List<?>>> ITEMS = List.of(
            Map.of("key", List.of("a")), Map.of("key", List.of("b")), Map.of("key", List.of("a")),
            Map.of("key", List.of("x")), Map.of());
    private static final Map<String, List<?>> SHARED =
            Map.of("tags", List.of("a", "b", "a"), "times", List.of(100, 200, 300));

    private static FeatureDagEngine engine(String config, boolean enable, boolean propagate) {
        var options = InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .propagateMissingInputs(propagate);
        if (enable) options.addFusionExtension(new SequenceFirstMatchFusion());
        return FeatureDagEngine.init(config, options.build());
    }

    @Test
    public void onlyExplicitOnlineRegistrationFusesAndColumnarResultsMatch() {
        var plain = engine(CONFIG, false, true);
        var fused = engine(CONFIG, true, true);
        assertFalse(plain.describePhysicalPlan().contains(PLAN));
        assertTrue(fused.describePhysicalPlan().contains(PLAN));
        assertFalse(FeatureDagEngine.init(CONFIG, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .onlineSequenceFusion(true).build()).describePhysicalPlan().contains(PLAN));
        assertFalse(FeatureDagEngine.init(CONFIG, InitOptions.builder().environment(ExecutionEnvironment.OFFLINE)
                .addFusionExtension(new SequenceFirstMatchFusion()).build()).describePhysicalPlan().contains(PLAN));
        var request = new OnlineColumnarGenerateRequest("r", SHARED, List.of("0", "1", "2", "3", "4"),
                Map.of("key", Arrays.asList("a", "b", "a", "x", null)));
        var columns = fused.generateColumnarResult(request).candidateFeatureColumns();
        assertEquals(List.of(100, 200, 100, -1, -1), columns.get("time"));
        assertEquals(plain.generateColumnarResult(request).candidateFeatureColumns(), columns);
        assertEquals(plain.generateColumnar(request).candidateFeatureValues(),
                fused.generateColumnar(request).candidateFeatureValues());
    }

    @Test
    public void borrowedValuesOnlyReadFirstMatchingTimestampOnScanAndIndex() {
        class Times extends java.util.AbstractList<Integer> implements RandomAccess {
            final List<Integer> reads = new ArrayList<>();
            @Override public Integer get(int i) { reads.add(i); return (i + 1) * 100; }
            @Override public int size() { return 3; }
        }
        var times = new Times();
        var request = OnlineGenerateRequest.borrowed("r",
                Map.of("tags", List.of("a", "b", "a"), "times", times), ITEMS);
        var rows = engine(CONFIG, true, true).generate(request).candidateFeatureValues();
        assertEquals(List.of(100, 200, 100, -1, -1), rows.stream().map(r -> r.get("time").getFirst()).toList());
        assertEquals(List.of(0, 1, 0), times.reads);
    }

    @Test
    public void invalidSuffixFailsOnScanAndIndexWithoutAffectingOtherRows() {
        var request = new OnlineGenerateRequest("r",
                Map.of("tags", List.of("a", "b", "a"), "times", List.of(100, 200)), ITEMS);
        var rows = engine(CONFIG, true, true).generate(request).candidateFeatureValues();
        assertEquals(engine(CONFIG, false, true).generate(request).candidateFeatureValues(), rows);
        assertEquals(List.of(-1, 200, -1, -1, -1), rows.stream().map(r -> r.get("time").getFirst()).toList());
    }

    @Test
    public void failuresWithoutDefaultKeepOriginalCause() {
        String config = CONFIG.replace(",\"dft\":-1", "");
        for (var shared : List.<Map<String, List<?>>>of(Map.of("tags", List.of("a", "a"), "times", List.of(1)),
                Map.of("tags", List.of("x"), "times", List.of(1)))) {
            var request = new OnlineGenerateRequest("r", shared, ITEMS.subList(0, 1));
            var plain = assertThrows(FeatureGenerationException.class,
                    () -> engine(config, false, false).generate(request));
            var fused = assertThrows(FeatureGenerationException.class,
                    () -> engine(config, true, false).generate(request));
            assertEquals(plain.featureName(), fused.featureName());
            assertEquals(cause(plain).getMessage(), cause(fused).getMessage());
        }
    }

    private static Throwable cause(Throwable error) {
        while (error.getCause() != null) error = error.getCause();
        return error;
    }

    @Test
    public void keepsSharedPositionsAndSlicesAndRejectsItemSequences() {
        for (String expression : List.of("find_indices(tags,key)", "slice_by_indices(times,find_indices(tags,key))")) {
            String config = CONFIG.replace("\n]}", """
                    ,{"name":"extra","definition_type":"DERIVED","type":"INT",
                      "expression":"get_seq_length(%s)"}
                    ]}
                    """.formatted(expression));
            assertFalse(engine(config, true, true).describePhysicalPlan().contains(PLAN));
        }
        assertFalse(engine(CONFIG.replace("USER", "ITEM"), true, true).describePhysicalPlan().contains(PLAN));
    }

    @Test
    public void combinesIndependentPluginsAndPreservesDefaultsWithPropagationDisabled() {
        String config = CONFIG.replace("\n]}", """
                ,{"name":"other","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
                {"name":"hits","definition_type":"DERIVED","type":"INT","expression":"min(get_seq_length(find_indices(other,key)),1)"}
                ]}
                """);
        var fused = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .onlineSequenceFusion(true).addFusionExtension(new SequenceFirstMatchFusion()).build());
        assertTrue(fused.describePhysicalPlan().contains(PLAN));
        assertTrue(fused.describePhysicalPlan().contains("executor=SPECIALIZED/sequence-match "));
        var request = new OnlineGenerateRequest("t", Map.of("tags", List.of("a", "b", "a"),
                "times", List.of(10, 20, 30), "other", List.of("x")), ITEMS.subList(0, 4));
        var actual = fused.generate(request).candidateFeatureValues();
        assertEquals(engine(config, false, false).generate(request).candidateFeatureValues(), actual);
        assertEquals(Map.of("time", List.of(-1), "hits", List.of(1)), actual.getLast());
    }

    @Test
    public void groupsIsolateLookupsAcrossDuplicatesMissingAndDifferentLengths() {
        var groups = new ArrayList<OnlineRequestGroup>();
        var random = new Random(42);
        for (int i = 0; i < 100; i++) {
            var tags = random.ints(random.nextInt(16), 0, 3).mapToObj(n -> "abc".substring(n, n + 1)).toList();
            var times = random.ints(random.nextInt(16), 1, 500).boxed().toList();
            groups.add(new OnlineRequestGroup("g" + i, i % 9 == 0 ? Map.of() : Map.of("tags", tags, "times", times),
                    i % 7 == 0 ? List.of() : ITEMS));
        }
        var request = new OnlineBatchGenerateRequest("batch", groups);
        var expected = engine(CONFIG, false, true).generateBatch(request).groupResults();
        var actual = engine(CONFIG, true, true).generateBatch(request).groupResults();
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals("group " + i, expected.get(i).candidateFeatureValues(), actual.get(i).candidateFeatureValues());
        }
    }
}
