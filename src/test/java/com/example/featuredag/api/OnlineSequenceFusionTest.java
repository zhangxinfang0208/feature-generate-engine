package com.example.featuredag.api;

import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.junit.Assert.*;

public class OnlineSequenceFusionTest {
    private static final String COUNT = "get_seq_length(find_indices(seq,app))";
    private static final String HIT = "min(" + COUNT + ",1)";
    private static final String CONFIG = """
            {"feature_set_name":"fusion","version":"1","features":[
              {"definition_type":"BASE","name":"seq","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"],"dft":"missing"},
              {"definition_type":"BASE","name":"app","type":"STRING","entity_scopes":["ITEM"],"dft":"missing"},
              %s
            ]}
            """;
    private static final List<Map<String, List<?>>> KEYS = List.of(
            Map.of("app", List.of("a")), Map.of("app", List.of("c")), Map.of("app", List.of("b")));

    private static String output(String name, String expr) {
        return """
                {"definition_type":"DERIVED","name":"%s","type":"INT","expression":"%s","dft":-2}
                """.formatted(name, expr);
    }

    private static FeatureDagEngine engine(String config, boolean enabled, boolean propagate) {
        return FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .propagateMissingInputs(propagate).onlineSequenceFusion(enabled).build());
    }

    private static long fused(FeatureDagEngine engine) {
        return engine.describePhysicalPlan().lines().filter(s -> s.contains("executor=SPECIALIZED/sequence-match ")).count();
    }

    @Test
    public void matchesOnlyExclusiveAnonymousChainsAndPreservesSharedCounts() {
        var both = CONFIG.formatted(output("hits", HIT) + "," + output("amount", COUNT));
        assertEquals(0, fused(FeatureDagEngine.init(both, InitOptions.online("plain"))));
        assertEquals(0, fused(FeatureDagEngine.init(both, InitOptions.builder()
                .environment(ExecutionEnvironment.OFFLINE).onlineSequenceFusion(true).build())));
        var e = engine(both, true, true);
        assertEquals(1, fused(e));
        assertTrue(e.describePhysicalPlan().contains("matchMode=FREQUENCY"));
        var req = new OnlineGenerateRequest("r", Map.of("seq", List.of("a", "a", "b")), KEYS);
        var rows = e.generate(req).candidateFeatureValues();
        assertEquals(List.of(List.of(2), List.of(0), List.of(1)), rows.stream().map(r -> r.get("amount")).toList());
        assertEquals(List.of(List.of(1), List.of(0), List.of(1)), rows.stream().map(r -> r.get("hits")).toList());
        var onlyHit = CONFIG.formatted(output("hits", HIT));
        var onlyPresence = engine(onlyHit, true, true);
        assertEquals(1, fused(onlyPresence));
        assertTrue(onlyPresence.describePhysicalPlan().contains("matchMode=PRESENCE"));
        var capped = engine(CONFIG.formatted(output("capped", "min(" + COUNT + ",2)")), true, true);
        assertEquals(1, fused(capped));
        assertTrue(capped.describePhysicalPlan().contains("matchMode=FREQUENCY"));
        assertEquals(List.of(2), capped.generate(new OnlineGenerateRequest("cap",
                Map.of("seq", List.of("a", "a", "a")), KEYS)).candidateFeatureValues().getFirst().get("capped"));
        assertEquals(0, fused(engine(both.replace("USER", "ITEM"), true, true)));
        assertEquals(0, fused(engine(both.replace("ITEM", "USER"), true, true)));
        assertEquals(0, fused(engine(both.replace("STRING", "INT").replace("\"missing\"", "0"), true, true)));
    }

    @Test
    public void independentChainsUseBothModesInOnePlanForScanAndIndex() {
        var config = CONFIG.formatted("""
                {"definition_type":"BASE","name":"other","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
                %s,%s
                """.formatted(output("hits", HIT), output("amount", "get_seq_length(find_indices(other,app))")));
        var optimized = engine(config, true, true);
        assertEquals(2, fused(optimized));
        var plan = optimized.describePhysicalPlan();
        assertTrue(plan.lines().anyMatch(line -> line.contains("rewriteRuleId=sequence-presence")
                && line.contains("matchMode=PRESENCE")));
        assertTrue(plan.lines().anyMatch(line -> line.contains("rewriteRuleId=sequence-frequency")
                && line.contains("matchMode=FREQUENCY")));
        var req = new OnlineGenerateRequest("both", Map.of(
                "seq", List.of("a", "a", "b", "b"),
                "other", List.of("a", "a", "b", "b", "b")), KEYS);
        var rows = optimized.generate(req).candidateFeatureValues();
        assertEquals(engine(config, false, true).generate(req).candidateFeatureValues(), rows);
        assertEquals(List.of(List.of(1), List.of(0), List.of(1)), rows.stream().map(r -> r.get("hits")).toList());
        assertEquals(List.of(List.of(2), List.of(0), List.of(3)), rows.stream().map(r -> r.get("amount")).toList());
    }

    @Test
    public void keepsNamedBoundaryAndSharedPositionsEvenWithTruncation() {
        String indices = """
                {"definition_type":"DERIVED","name":"idx","type":"INT","value_shape":"SEQUENCE",
                 "expression":"find_indices(seq,app)","dft":-9,"seq_max_length":15}
                """;
        for (String expr : List.of(COUNT, "get_seq_length(idx)")) {
            var config = CONFIG.formatted(indices + "," + output("count", expr));
            var e = engine(config, true, true);
            assertEquals(0, fused(e));
            var result = e.generate(new OnlineGenerateRequest("r",
                    Map.of("seq", Collections.nCopies(500, "a")), KEYS)).candidateFeatureValues().getFirst();
            assertEquals(15, result.get("idx").size());
            assertEquals(List.of(500), result.get("count"));
        }
    }

    @Test
    public void matchesUnfusedAcrossGroupsEmptyMissingAndColumnarInput() {
        for (String expr : List.of(HIT, COUNT)) {
            var config = CONFIG.formatted(output("v", expr));
            var plain = engine(config, false, true);
            var optimized = engine(config, true, true);
            assertEquals(1, fused(optimized));
            List<Map<String,List<?>>> keys = List.of(KEYS.get(0), Map.of(), KEYS.get(2));
            var groups = List.of(new OnlineRequestGroup("g1", Map.of("seq", List.of("a", "a")), keys),
                    new OnlineRequestGroup("empty", Map.of(), List.of()),
                    new OnlineRequestGroup("g2", Map.of("seq", List.of("b")), keys),
                    new OnlineRequestGroup("g3", Map.of(), keys),
                    new OnlineRequestGroup("g4", Map.of("seq", List.of()), keys));
            var req = new OnlineBatchGenerateRequest("groups", groups);
            var expected = plain.generateBatch(req).groupResults();
            var actual = optimized.generateBatch(req).groupResults();
            assertEquals(groups.size(), actual.size());
            for (int i = 0; i < groups.size(); i++) {
                assertEquals(expected.get(i).candidateFeatureValues(), actual.get(i).candidateFeatureValues());
            }
            var col = new OnlineColumnarGenerateRequest("col", Map.of("seq", List.of("42", "42")),
                    List.of("a", "b", "c"), Map.of("app", java.util.Arrays.asList("42", null, 42)));
            assertEquals(plain.generateColumnar(col).candidateFeatureValues(),
                    optimized.generateColumnar(col).candidateFeatureValues());
        }
    }

    @Test
    public void preservesMissingDefaultsAndFailureLocationWithPropagationOff() {
        var req = new OnlineGenerateRequest("absent", Map.of(), KEYS);
        String withDefault = CONFIG.formatted(output("v", COUNT));
        String withoutDefault = withDefault.replace(",\"dft\":-2", "");
        var plain = engine(withDefault, false, false).generate(req).candidateFeatureValues();
        assertEquals(plain, engine(withDefault, true, false).generate(req).candidateFeatureValues());
        var before = assertThrows(FeatureGenerationException.class,
                () -> engine(withoutDefault, false, false).generate(req));
        var after = assertThrows(FeatureGenerationException.class,
                () -> engine(withoutDefault, true, false).generate(req));
        assertEquals(before.featureName(), after.featureName());
        assertEquals(rootCause(before).getClass(), rootCause(after).getClass());
        assertEquals(rootCause(before).getMessage(), rootCause(after).getMessage());
    }

    private static Throwable rootCause(Throwable error) {
        while (error.getCause() != null) error = error.getCause();
        return error;
    }

    @Test
    public void firstHealthyRowDoesNotRequireHashingAndLaterFailuresStayLocal() {
        Object badKey = new Object() {
            @Override public int hashCode() { throw new IllegalArgumentException("not hashable"); }
        };
        var req = new OnlineGenerateRequest("mixed", Map.of("seq", List.of("a", "a", "b")),
                List.of(Map.of(), Map.of("app", List.of(badKey)), Map.of("app", List.of(badKey)), KEYS.get(0)));
        for (var expr : List.of(COUNT, HIT)) {
            String config = CONFIG.formatted(output("v", expr));
            var before = engine(config, false, true).generate(req).candidateFeatureValues();
            assertEquals(List.of(0), before.get(1).get("v"));
            assertEquals(List.of(-2), before.get(2).get("v"));
            assertEquals(before, engine(config, true, true).generate(req).candidateFeatureValues());
        }
    }

    @Test
    public void sameEngineSupportsConcurrentRequestsWithIndependentHistories() throws Exception {
        var config = CONFIG.formatted(output("v", COUNT));
        var optimized = engine(config, true, false);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var runs = java.util.stream.IntStream.rangeClosed(1, 40).mapToObj(n -> pool.submit(() -> {
                var request = new OnlineGenerateRequest("r" + n, Map.of("seq", Collections.nCopies(n, "a")), KEYS);
                assertEquals(List.of(n), optimized.generate(request).candidateFeatureValues().getFirst().get("v"));
            })).toList();
            for (var run : runs) run.get();
        }
    }
}
