package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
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
    private static final String CONFIG = ""
            + "{\"feature_set_name\":\"lookup\",\"version\":\"1\",\"features\":[\n"
            + "  {\"name\":\"tags\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"times\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"key\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"name\":\"time\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"dft\":-1,\n"
            + "   \"expression\":\"first_element(slice_by_indices(times,find_indices(tags,key)))\"}\n"
            + "]}\n";
    private static final List<Map<String, List<?>>> ITEMS = Jdk8Compat.<Map<String, List<?>>>listOf(
            Jdk8Compat.<String, List<?>>mapOf("key", Jdk8Compat.listOf("a")),
            Jdk8Compat.<String, List<?>>mapOf("key", Jdk8Compat.listOf("b")),
            Jdk8Compat.<String, List<?>>mapOf("key", Jdk8Compat.listOf("a")),
            Jdk8Compat.<String, List<?>>mapOf("key", Jdk8Compat.listOf("x")),
            Jdk8Compat.<String, List<?>>mapOf());
    private static final Map<String, List<?>> SHARED = Jdk8Compat.<String, List<?>>mapOf(
            "tags", Jdk8Compat.listOf("a", "b", "a"),
            "times", Jdk8Compat.listOf(100, 200, 300));

    private static FeatureDagEngine engine(String config, boolean enable, boolean propagate) {
        InitOptions.Builder options = InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .propagateMissingInputs(propagate);
        if (enable) options.addFusionExtension(new SequenceFirstMatchFusion());
        return FeatureDagEngine.init(config, options.build());
    }

    @Test
    public void onlyExplicitOnlineRegistrationFusesAndColumnarResultsMatch() {
        FeatureDagEngine plain = engine(CONFIG, false, true);
        FeatureDagEngine fused = engine(CONFIG, true, true);
        assertFalse(plain.describePhysicalPlan().contains(PLAN));
        assertTrue(fused.describePhysicalPlan().contains(PLAN));
        assertFalse(FeatureDagEngine.init(CONFIG, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .onlineSequenceFusion(true).build()).describePhysicalPlan().contains(PLAN));
        assertFalse(FeatureDagEngine.init(CONFIG, InitOptions.builder().environment(ExecutionEnvironment.OFFLINE)
                .addFusionExtension(new SequenceFirstMatchFusion()).build()).describePhysicalPlan().contains(PLAN));
        OnlineColumnarGenerateRequest request = new OnlineColumnarGenerateRequest(
                "r", SHARED, Jdk8Compat.listOf("0", "1", "2", "3", "4"),
                Jdk8Compat.<String, List<?>>mapOf("key", Arrays.<String>asList("a", "b", "a", "x", null)));
        Map<String, List<?>> columns = fused.generateColumnarResult(request).candidateFeatureColumns();
        assertEquals(Jdk8Compat.listOf(100, 200, 100, -1, -1), columns.get("time"));
        assertEquals(plain.generateColumnarResult(request).candidateFeatureColumns(), columns);
        assertEquals(plain.generateColumnar(request).candidateFeatureValues(),
                fused.generateColumnar(request).candidateFeatureValues());
    }

    @Test
    public void borrowedValuesOnlyReadFirstMatchingTimestampOnScanAndIndex() {
        class Times extends java.util.AbstractList<Integer> implements RandomAccess {
            final List<Integer> reads = new ArrayList<Integer>();
            @Override public Integer get(int i) { reads.add(i); return (i + 1) * 100; }
            @Override public int size() { return 3; }
        }
        Times times = new Times();
        OnlineGenerateRequest request = OnlineGenerateRequest.borrowed("r",
                Jdk8Compat.<String, List<?>>mapOf("tags", Jdk8Compat.listOf("a", "b", "a"), "times", times), ITEMS);
        List<Map<String, List<?>>> rows = engine(CONFIG, true, true).generate(request).candidateFeatureValues();
        assertEquals(Jdk8Compat.listOf(100, 200, 100, -1, -1),
                Jdk8Compat.<Object>toList(rows.stream().<Object>map(r -> Jdk8Compat.first(r.get("time")))));
        assertEquals(Jdk8Compat.listOf(0, 1, 0), times.reads);
    }

    @Test
    public void invalidSuffixFailsOnScanAndIndexWithoutAffectingOtherRows() {
        OnlineGenerateRequest request = new OnlineGenerateRequest("r",
                Jdk8Compat.<String, List<?>>mapOf(
                        "tags", Jdk8Compat.listOf("a", "b", "a"),
                        "times", Jdk8Compat.listOf(100, 200)), ITEMS);
        List<Map<String, List<?>>> rows = engine(CONFIG, true, true).generate(request).candidateFeatureValues();
        assertEquals(engine(CONFIG, false, true).generate(request).candidateFeatureValues(), rows);
        assertEquals(Jdk8Compat.listOf(-1, 200, -1, -1, -1),
                Jdk8Compat.<Object>toList(rows.stream().<Object>map(r -> Jdk8Compat.first(r.get("time")))));
    }

    @Test
    public void failuresWithoutDefaultKeepOriginalCause() {
        String config = CONFIG.replace(",\"dft\":-1", "");
        for (Map<String, List<?>> shared : Jdk8Compat.<Map<String, List<?>>>listOf(
                Jdk8Compat.<String, List<?>>mapOf("tags", Jdk8Compat.listOf("a", "a"), "times", Jdk8Compat.listOf(1)),
                Jdk8Compat.<String, List<?>>mapOf("tags", Jdk8Compat.listOf("x"), "times", Jdk8Compat.listOf(1)))) {
            OnlineGenerateRequest request = new OnlineGenerateRequest("r", shared, ITEMS.subList(0, 1));
            FeatureGenerationException plain = assertThrows(FeatureGenerationException.class,
                    () -> engine(config, false, false).generate(request));
            FeatureGenerationException fused = assertThrows(FeatureGenerationException.class,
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
        for (String expression : Jdk8Compat.listOf("find_indices(tags,key)", "slice_by_indices(times,find_indices(tags,key))")) {
            String config = CONFIG.replace("\n]}", String.format(""
                    + ",{\"name\":\"extra\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\n"
                    + "  \"expression\":\"get_seq_length(%s)\"}\n"
                    + "]}\n", expression));
            assertFalse(engine(config, true, true).describePhysicalPlan().contains(PLAN));
        }
        assertFalse(engine(CONFIG.replace("USER", "ITEM"), true, true).describePhysicalPlan().contains(PLAN));
    }

    @Test
    public void combinesIndependentPluginsAndPreservesDefaultsWithPropagationDisabled() {
        String config = CONFIG.replace("\n]}", ""
                + ",{\"name\":\"other\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
                + "{\"name\":\"hits\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"min(get_seq_length(find_indices(other,key)),1)\"}\n"
                + "]}\n");
        FeatureDagEngine fused = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .onlineSequenceFusion(true).addFusionExtension(new SequenceFirstMatchFusion()).build());
        assertTrue(fused.describePhysicalPlan().contains(PLAN));
        assertTrue(fused.describePhysicalPlan().contains("executor=SPECIALIZED/sequence-match "));
        OnlineGenerateRequest request = new OnlineGenerateRequest("t", Jdk8Compat.<String, List<?>>mapOf(
                "tags", Jdk8Compat.listOf("a", "b", "a"),
                "times", Jdk8Compat.listOf(10, 20, 30),
                "other", Jdk8Compat.listOf("x")), ITEMS.subList(0, 4));
        List<Map<String, List<?>>> actual = fused.generate(request).candidateFeatureValues();
        assertEquals(engine(config, false, false).generate(request).candidateFeatureValues(), actual);
        assertEquals(Jdk8Compat.<String, List<?>>mapOf("time", Jdk8Compat.listOf(-1), "hits", Jdk8Compat.listOf(1)),
                Jdk8Compat.last(actual));
    }

    @Test
    public void groupsIsolateLookupsAcrossDuplicatesMissingAndDifferentLengths() {
        List<OnlineRequestGroup> groups = new ArrayList<OnlineRequestGroup>();
        Random random = new Random(42);
        for (int i = 0; i < 100; i++) {
            List<String> tags = Jdk8Compat.<String>toList(
                    random.ints(random.nextInt(16), 0, 3).mapToObj(n -> "abc".substring(n, n + 1)));
            List<Integer> times = Jdk8Compat.<Integer>toList(
                    random.ints(random.nextInt(16), 1, 500).boxed());
            groups.add(new OnlineRequestGroup("g" + i,
                    i % 9 == 0
                            ? Jdk8Compat.<String, List<?>>mapOf()
                            : Jdk8Compat.<String, List<?>>mapOf("tags", tags, "times", times),
                    i % 7 == 0 ? Jdk8Compat.<Map<String, List<?>>>listOf() : ITEMS));
        }
        OnlineBatchGenerateRequest request = new OnlineBatchGenerateRequest("batch", groups);
        List<GenerateResult> expected = engine(CONFIG, false, true).generateBatch(request).groupResults();
        List<GenerateResult> actual = engine(CONFIG, true, true).generateBatch(request).groupResults();
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals("group " + i, expected.get(i).candidateFeatureValues(), actual.get(i).candidateFeatureValues());
        }
    }
}
