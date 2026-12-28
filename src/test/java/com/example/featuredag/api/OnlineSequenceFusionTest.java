package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.junit.Assert.*;

public class OnlineSequenceFusionTest {
    private static final String COUNT = "get_seq_length(find_indices(seq,app))";
    private static final String HIT = "min(" + COUNT + ",1)";
    private static final String CONFIG = ""
            + "{\"feature_set_name\":\"fusion\",\"version\":\"1\",\"features\":[\n"
            + "  {\"definition_type\":\"BASE\",\"name\":\"seq\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"],\"dft\":\"missing\"},\n"
            + "  {\"definition_type\":\"BASE\",\"name\":\"app\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"],\"dft\":\"missing\"},\n"
            + "  %s\n"
            + "]}\n";
    private static final List<Map<String, List<?>>> KEYS = Jdk8Compat.<Map<String, List<?>>>listOf(
            Jdk8Compat.<String, List<?>>mapOf("app", Jdk8Compat.listOf("a")),
            Jdk8Compat.<String, List<?>>mapOf("app", Jdk8Compat.listOf("c")),
            Jdk8Compat.<String, List<?>>mapOf("app", Jdk8Compat.listOf("b")));

    private static String output(String name, String expr) {
        return String.format(
                "{\"definition_type\":\"DERIVED\",\"name\":\"%s\",\"type\":\"INT\",\"expression\":\"%s\",\"dft\":-2}\n",
                name, expr);
    }

    private static Stream<String> lines(String text) {
        return Arrays.stream(text.split("\\R"));
    }

    private static FeatureDagEngine engine(String config, boolean enabled, boolean propagate) {
        return FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .propagateMissingInputs(propagate).onlineSequenceFusion(enabled).build());
    }

    private static long fused(FeatureDagEngine engine) {
        return lines(engine.describePhysicalPlan()).filter(s -> s.contains("executor=SPECIALIZED/sequence-match ")).count();
    }

    @Test
    public void matchesOnlyExclusiveAnonymousChainsAndPreservesSharedCounts() {
        String both = String.format(CONFIG, output("hits", HIT) + "," + output("amount", COUNT));
        assertEquals(0, fused(FeatureDagEngine.init(both, InitOptions.online("plain"))));
        assertEquals(0, fused(FeatureDagEngine.init(both, InitOptions.builder()
                .environment(ExecutionEnvironment.OFFLINE).onlineSequenceFusion(true).build())));
        FeatureDagEngine e = engine(both, true, true);
        assertEquals(1, fused(e));
        assertTrue(e.describePhysicalPlan().contains("matchMode=FREQUENCY"));
        OnlineGenerateRequest req = new OnlineGenerateRequest(
                "r", Jdk8Compat.<String, List<?>>mapOf("seq", Jdk8Compat.listOf("a", "a", "b")), KEYS);
        List<Map<String, List<?>>> rows = e.generate(req).candidateFeatureValues();
        assertEquals(Jdk8Compat.<List<Integer>>listOf(Jdk8Compat.listOf(2), Jdk8Compat.listOf(0), Jdk8Compat.listOf(1)),
                Jdk8Compat.<List<?>>toList(rows.stream().<List<?>>map(r -> r.get("amount"))));
        assertEquals(Jdk8Compat.<List<Integer>>listOf(Jdk8Compat.listOf(1), Jdk8Compat.listOf(0), Jdk8Compat.listOf(1)),
                Jdk8Compat.<List<?>>toList(rows.stream().<List<?>>map(r -> r.get("hits"))));
        String onlyHit = String.format(CONFIG, output("hits", HIT));
        FeatureDagEngine onlyPresence = engine(onlyHit, true, true);
        assertEquals(1, fused(onlyPresence));
        assertTrue(onlyPresence.describePhysicalPlan().contains("matchMode=PRESENCE"));
        FeatureDagEngine capped = engine(String.format(CONFIG, output("capped", "min(" + COUNT + ",2)")), true, true);
        assertEquals(1, fused(capped));
        assertTrue(capped.describePhysicalPlan().contains("matchMode=FREQUENCY"));
        assertEquals(Jdk8Compat.listOf(2), Jdk8Compat.first(capped.generate(new OnlineGenerateRequest("cap",
                Jdk8Compat.<String, List<?>>mapOf("seq", Jdk8Compat.listOf("a", "a", "a")), KEYS)).candidateFeatureValues()).get("capped"));
        assertEquals(0, fused(engine(both.replace("USER", "ITEM"), true, true)));
        assertEquals(0, fused(engine(both.replace("ITEM", "USER"), true, true)));
        assertEquals(0, fused(engine(both.replace("STRING", "INT").replace("\"missing\"", "0"), true, true)));
    }

    @Test
    public void independentChainsUseBothModesInOnePlanForScanAndIndex() {
        String config = String.format(CONFIG, String.format(""
                + "{\"definition_type\":\"BASE\",\"name\":\"other\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
                + "%s,%s\n",
                output("hits", HIT), output("amount", "get_seq_length(find_indices(other,app))")));
        FeatureDagEngine optimized = engine(config, true, true);
        assertEquals(2, fused(optimized));
        String plan = optimized.describePhysicalPlan();
        assertTrue(lines(plan).anyMatch(line -> line.contains("rewriteRuleId=sequence-presence")
                && line.contains("matchMode=PRESENCE")));
        assertTrue(lines(plan).anyMatch(line -> line.contains("rewriteRuleId=sequence-frequency")
                && line.contains("matchMode=FREQUENCY")));
        OnlineGenerateRequest req = new OnlineGenerateRequest("both", Jdk8Compat.<String, List<?>>mapOf(
                "seq", Jdk8Compat.listOf("a", "a", "b", "b"),
                "other", Jdk8Compat.listOf("a", "a", "b", "b", "b")), KEYS);
        List<Map<String, List<?>>> rows = optimized.generate(req).candidateFeatureValues();
        assertEquals(engine(config, false, true).generate(req).candidateFeatureValues(), rows);
        assertEquals(Jdk8Compat.<List<Integer>>listOf(Jdk8Compat.listOf(1), Jdk8Compat.listOf(0), Jdk8Compat.listOf(1)),
                Jdk8Compat.<List<?>>toList(rows.stream().<List<?>>map(r -> r.get("hits"))));
        assertEquals(Jdk8Compat.<List<Integer>>listOf(Jdk8Compat.listOf(2), Jdk8Compat.listOf(0), Jdk8Compat.listOf(3)),
                Jdk8Compat.<List<?>>toList(rows.stream().<List<?>>map(r -> r.get("amount"))));
    }

    @Test
    public void keepsNamedBoundaryAndSharedPositionsEvenWithTruncation() {
        String indices = ""
                + "{\"definition_type\":\"DERIVED\",\"name\":\"idx\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\n"
                + " \"expression\":\"find_indices(seq,app)\",\"dft\":-9,\"seq_max_length\":15}\n";
        for (String expr : Jdk8Compat.listOf(COUNT, "get_seq_length(idx)")) {
            String config = String.format(CONFIG, indices + "," + output("count", expr));
            FeatureDagEngine e = engine(config, true, true);
            assertEquals(0, fused(e));
            Map<String, List<?>> result = Jdk8Compat.first(e.generate(new OnlineGenerateRequest("r",
                    Jdk8Compat.<String, List<?>>mapOf("seq", Collections.nCopies(500, "a")), KEYS)).candidateFeatureValues());
            assertEquals(15, result.get("idx").size());
            assertEquals(Jdk8Compat.listOf(500), result.get("count"));
        }
    }

    @Test
    public void matchesUnfusedAcrossGroupsEmptyMissingAndColumnarInput() {
        for (String expr : Jdk8Compat.listOf(HIT, COUNT)) {
            String config = String.format(CONFIG, output("v", expr));
            FeatureDagEngine plain = engine(config, false, true);
            FeatureDagEngine optimized = engine(config, true, true);
            assertEquals(1, fused(optimized));
            List<Map<String, List<?>>> keys = Jdk8Compat.<Map<String, List<?>>>listOf(
                    KEYS.get(0), Jdk8Compat.<String, List<?>>mapOf(), KEYS.get(2));
            List<OnlineRequestGroup> groups = Jdk8Compat.listOf(
                    new OnlineRequestGroup("g1", Jdk8Compat.<String, List<?>>mapOf("seq", Jdk8Compat.listOf("a", "a")), keys),
                    new OnlineRequestGroup("empty", Jdk8Compat.<String, List<?>>mapOf(), Jdk8Compat.<Map<String, List<?>>>listOf()),
                    new OnlineRequestGroup("g2", Jdk8Compat.<String, List<?>>mapOf("seq", Jdk8Compat.listOf("b")), keys),
                    new OnlineRequestGroup("g3", Jdk8Compat.<String, List<?>>mapOf(), keys),
                    new OnlineRequestGroup("g4", Jdk8Compat.<String, List<?>>mapOf("seq", Jdk8Compat.<String>listOf()), keys));
            OnlineBatchGenerateRequest req = new OnlineBatchGenerateRequest("groups", groups);
            List<GenerateResult> expected = plain.generateBatch(req).groupResults();
            List<GenerateResult> actual = optimized.generateBatch(req).groupResults();
            assertEquals(groups.size(), actual.size());
            for (int i = 0; i < groups.size(); i++) {
                assertEquals(expected.get(i).candidateFeatureValues(), actual.get(i).candidateFeatureValues());
            }
            OnlineColumnarGenerateRequest col = new OnlineColumnarGenerateRequest("col",
                    Jdk8Compat.<String, List<?>>mapOf("seq", Jdk8Compat.listOf("42", "42")),
                    Jdk8Compat.listOf("a", "b", "c"),
                    Jdk8Compat.<String, List<?>>mapOf("app", Arrays.<Object>asList("42", null, 42)));
            assertEquals(plain.generateColumnar(col).candidateFeatureValues(),
                    optimized.generateColumnar(col).candidateFeatureValues());
        }
    }

    @Test
    public void preservesMissingDefaultsAndFailureLocationWithPropagationOff() {
        OnlineGenerateRequest req = new OnlineGenerateRequest("absent", Jdk8Compat.<String, List<?>>mapOf(), KEYS);
        String withDefault = String.format(CONFIG, output("v", COUNT));
        String withoutDefault = withDefault.replace(",\"dft\":-2", "");
        List<Map<String, List<?>>> plain = engine(withDefault, false, false).generate(req).candidateFeatureValues();
        assertEquals(plain, engine(withDefault, true, false).generate(req).candidateFeatureValues());
        FeatureGenerationException before = assertThrows(FeatureGenerationException.class,
                () -> engine(withoutDefault, false, false).generate(req));
        FeatureGenerationException after = assertThrows(FeatureGenerationException.class,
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
        OnlineGenerateRequest req = new OnlineGenerateRequest("mixed",
                Jdk8Compat.<String, List<?>>mapOf("seq", Jdk8Compat.listOf("a", "a", "b")),
                Jdk8Compat.<Map<String, List<?>>>listOf(
                        Jdk8Compat.<String, List<?>>mapOf(),
                        Jdk8Compat.<String, List<?>>mapOf("app", Jdk8Compat.<Object>listOf(badKey)),
                        Jdk8Compat.<String, List<?>>mapOf("app", Jdk8Compat.<Object>listOf(badKey)),
                        KEYS.get(0)));
        for (String expr : Jdk8Compat.listOf(COUNT, HIT)) {
            String config = String.format(CONFIG, output("v", expr));
            List<Map<String, List<?>>> before = engine(config, false, true).generate(req).candidateFeatureValues();
            assertEquals(Jdk8Compat.listOf(0), before.get(1).get("v"));
            assertEquals(Jdk8Compat.listOf(-2), before.get(2).get("v"));
            assertEquals(before, engine(config, true, true).generate(req).candidateFeatureValues());
        }
    }

    @Test
    public void sameEngineSupportsConcurrentRequestsWithIndependentHistories() throws Exception {
        String config = String.format(CONFIG, output("v", COUNT));
        final FeatureDagEngine optimized = engine(config, true, false);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> runs = new ArrayList<Future<?>>(40);
            for (int i = 1; i <= 40; i++) {
                final int n = i;
                runs.add(pool.submit(() -> {
                    OnlineGenerateRequest request = new OnlineGenerateRequest(
                            "r" + n,
                            Jdk8Compat.<String, List<?>>mapOf("seq", Collections.nCopies(n, "a")),
                            KEYS);
                    assertEquals(Jdk8Compat.listOf(n),
                            Jdk8Compat.first(optimized.generate(request).candidateFeatureValues()).get("v"));
                }));
            }
            for (Future<?> run : runs) run.get();
        } finally {
            pool.shutdownNow();
        }
    }
}
