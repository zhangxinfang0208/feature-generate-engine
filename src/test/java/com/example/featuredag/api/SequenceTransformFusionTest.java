package com.example.featuredag.api;

import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.ExecutionDiagnostics;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.*;

public class SequenceTransformFusionTest {
    private static final String PAIR = "intersection(find_indices(a,x),find_indices(b,y))";
    private static final String LEFT = "slice_by_indices(a," + PAIR + ")";
    private static final String RIGHT = "slice_by_indices(b," + PAIR + ")";
    private static final String PREFIX = "zip_concat(" + LEFT + "," + RIGHT + ")";
    private static final String DELTA = "calc_delta_seq(slice_by_indices(ts," + PAIR
            + "),div(now,1000),{\\\"divisor\\\":3600,\\\"need_ceil\\\":1})";
    private static final String CONFIG =
            "{\"feature_set_name\":\"seq\",\"version\":\"1\",\"features\":["
            + "{\"name\":\"a\",\"definition_type\":\"BASE\",\"type\":\"BIGINT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"b\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"ts\",\"definition_type\":\"BASE\",\"type\":\"BIGINT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"now\",\"definition_type\":\"BASE\",\"type\":\"BIGINT\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"BIGINT\",\"entity_scopes\":[\"ITEM\"]},"
            + "{\"name\":\"y\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},"
            + "%s"
            + "]}";
    private static final Map<String, List<?>> SHARED = shared(
            Arrays.asList(3600L, 7200L, 3601L, 7199L), 7200000L);

    private static Map<String, List<?>> shared(List<Long> times, Long now) {
        Map<String, List<?>> values = new LinkedHashMap<String, List<?>>();
        values.put("a", Arrays.asList(7L, 2L, 7L, 7L));
        values.put("b", Arrays.asList("p", "q", "q", "p"));
        if (times != null) values.put("ts", times);
        if (now != null) values.put("now", Collections.singletonList(now));
        return Collections.unmodifiableMap(values);
    }

    private static Map<String, List<?>> items(List<Long> x, List<String> y) {
        Map<String, List<?>> values = new LinkedHashMap<String, List<?>>();
        values.put("x", x);
        values.put("y", y);
        return values;
    }

    private static Stream<String> lines(String plan) {
        return Arrays.stream(plan.split("\n"));
    }

    private static String feature(String name, String expression, boolean count) {
        return String.format("{\"name\":\"%s\",\"definition_type\":\"DERIVED\",\"type\":\"%s\",\"value_shape\":\"%s\",\"dft\":%s,\"expression\":\"%s\"}",
                name, count ? "INT" : "STRING", count ? "SCALAR" : "SEQUENCE",
                count ? "-1" : "\"bad-" + name + "\"", expression);
    }

    private static String outputs() {
        return String.format(CONFIG, String.join(",",
                feature("n", "get_seq_length(" + PAIR + ")", true),
                feature("z", "zip_concat(zip_concat(" + PREFIX + "," + LEFT + ")," + DELTA + ")", false),
                feature("z2", "zip_concat(" + PREFIX + "," + DELTA + ")", false),
                feature("shared", "zip_concat(zip_concat(a,b),ts)", false)));
    }

    private static FeatureDagEngine engine(String config, boolean fusion, boolean propagate) {
        return FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .fusionEnabled(fusion).propagateMissingInputs(propagate).build());
    }

    private static OnlineColumnarGenerateRequest request(Map<String, List<?>> shared, boolean missing) {
        return new OnlineColumnarGenerateRequest("r", shared, Arrays.asList("0", "1", "2", "3", "4"),
                items(Arrays.asList(7L, 2L, 8L, 7L, missing ? null : 7L),
                        Arrays.asList("p", "q", "q", "p", "q")));
    }

    @Test public void onlyCountConsumesExclusiveIntersectionAndKeepsBothPositionInputs() {
        String config = String.format(CONFIG, feature("n", "get_seq_length(" + PAIR + ")", true));
        FeatureDagEngine fused = engine(config, true, true);
        String plan = fused.describePhysicalPlan();
        assertTrue(lines(plan).anyMatch(line -> line.contains("rewriteRuleId=position-intersection-count")
                && line.contains("mode=COUNT")));
        assertEquals(2, lines(plan).filter(l -> l.contains("operatorName=find_indices")).count());
        assertFalse(engine(config, false, true).describePhysicalPlan().contains("SPECIALIZED/"));
        assertEquals(Arrays.asList(2, 1, 0, 2, -1),
                fused.generateColumnarResult(request(SHARED, true)).candidateFeatureColumns().get("n"));
    }

    @Test public void sharedIntersectionAndPrefixRemainAvailableAndExclusiveWorkFuses() {
        FeatureDagEngine fused = engine(outputs(), true, true);
        String plan = fused.describePhysicalPlan();
        assertEquals(1, lines(plan).filter(l -> l.contains("rewriteRuleId=position-intersection")
                && l.contains("mode=POSITIONS")).count());
        assertFalse(plan.contains("position-intersection-count"));
        assertTrue(plan.contains("operatorName=get_seq_length"));
        assertEquals(1, lines(plan).filter(l -> l.contains("rewriteRuleId=sequence-element-wise")
                && l.contains("calc_delta_seq(seq=0,arity=3,DOUBLE)")).count());
        assertTrue(lines(plan).anyMatch(l -> l.contains("rewriteRuleId=sequence-zip") && l.contains("mode=ZIP")));
        assertTrue(lines(plan).anyMatch(l -> l.contains("rewriteRuleId=sequence-zip")
                && l.contains("stage=REQUEST_SHARED")));
        OnlineColumnarGenerateResult result = fused.generateColumnarResult(request(SHARED, true));
        assertEquals(Arrays.asList("7#p#7#1.0", "7#p#7#1.0"), result.candidateFeatureColumns().get("z").get(0));
        assertEquals(Arrays.asList("7#p#1.0", "7#p#1.0"), result.candidateFeatureColumns().get("z2").get(0));
        assertEquals(Collections.emptyList(), result.candidateFeatureColumns().get("z").get(2));
        assertEquals(Arrays.asList("bad-z"), result.candidateFeatureColumns().get("z").get(4));
    }

    @Test public void nestedZipFlattensTwoDistinctSlicesAndRoundedHoursPerCandidate() {
        String config = String.format(CONFIG, feature("z", "zip_concat(" + PREFIX + "," + DELTA + ")", false));
        FeatureDagEngine fused = engine(config, true, true);
        String plan = fused.describePhysicalPlan();
        assertEquals(1, lines(plan).filter(line -> line.contains("rewriteRuleId=sequence-zip")).count());
        assertFalse(plan.contains("operatorName=zip_concat"));
        assertFalse(plan.contains("operatorName=slice_by_indices"));
        OnlineColumnarGenerateRequest input = request(SHARED, true);
        Map<String, List<?>> columns = fused.generateColumnarResult(input).candidateFeatureColumns();
        assertEquals(engine(config, false, true).generateColumnarResult(input).candidateFeatureColumns(), columns);
        List<String> repeated = Arrays.asList("7#p#1.0", "7#p#1.0");
        assertEquals(Arrays.<List<?>>asList(repeated, Collections.singletonList("2#q#0.0"),
                Collections.<String>emptyList(), repeated, Collections.singletonList("bad-z")), columns.get("z"));
    }

    @Test public void groupedOnlinePreservesEmptyGroupsRepeatedKeysAndRowFailures() {
        Map<String, List<?>> shortTimes = shared(Arrays.asList(3600L, 3601L), 7200000L);
        List<Map<String, List<?>>> candidates = Arrays.<Map<String, List<?>>>asList(
                items(Collections.singletonList(7L), Collections.singletonList("p")),
                items(Collections.singletonList(2L), Collections.singletonList("q")));
        OnlineBatchGenerateRequest batch = new OnlineBatchGenerateRequest("b", Arrays.asList(
                new OnlineRequestGroup("short", shortTimes, candidates),
                new OnlineRequestGroup("empty", SHARED, Collections.<Map<String, List<?>>>emptyList()),
                new OnlineRequestGroup("full", SHARED, candidates)));
        for (boolean propagate : Arrays.asList(false, true)) {
            FeatureDagEngine plain = engine(outputs(), false, propagate);
            FeatureDagEngine fused = engine(outputs(), true, propagate);
            List<GenerateResult> a = plain.generateBatch(batch).groupResults();
            List<GenerateResult> b = fused.generateBatch(batch).groupResults();
            assertEquals(a.size(), b.size());
            for (int i = 0; i < a.size(); i++) {
                assertEquals(a.get(i).executionId(), b.get(i).executionId());
                assertEquals(a.get(i).featureValues(), b.get(i).featureValues());
                assertEquals(a.get(i).candidateFeatureValues(), b.get(i).candidateFeatureValues());
            }
            assertEquals(Arrays.asList("bad-z"), b.get(0).candidateFeatureValues().get(0).get("z"));
            assertEquals(Arrays.asList("2#q#2#1.0"), b.get(0).candidateFeatureValues().get(1).get("z"));
            for (Map<String, List<?>> data : Arrays.asList(SHARED, shortTimes)) {
                OnlineColumnarGenerateRequest req = request(data, propagate);
                OnlineColumnarGenerateResult expected = plain.generateColumnarResult(req);
                OnlineColumnarGenerateResult actual = fused.generateColumnarResult(req);
                assertEquals(expected.sharedFeatureValues(), actual.sharedFeatureValues());
                assertEquals(expected.candidateFeatureColumns(), actual.candidateFeatureColumns());
            }
        }
    }

    @Test public void arbitraryIntersectionAndCustomDelimitersStayGeneric() {
        String config = String.format(CONFIG, String.join(",",
                feature("n", "get_seq_length(intersection(a,ts))", true),
                feature("z", "zip_concat(zip_concat(a,b,{\\\"delimiter\\\":\\\"/\\\"}),ts)", false)));
        FeatureDagEngine engine = engine(config, true, true);
        assertFalse(engine.describePhysicalPlan().contains("SPECIALIZED/"));
        assertEquals("7/p#3600",
                engine.generateColumnarResult(request(SHARED, false)).sharedFeatureValues().get("z").get(0));
    }

    @Test public void repeatedAndOutOfOrderIndicesUseEachColumnsOwnPositions() {
        String config = String.format(CONFIG, feature("z",
                "zip_concat(slice_by_indices(a,[1,0,1]),slice_by_indices(b,[2,0,3]))", false));
        FeatureDagEngine fused = engine(config, true, false);
        String plan = fused.describePhysicalPlan();
        assertTrue(plan.contains("rewriteRuleId=sequence-zip"));
        assertFalse(plan.contains("operatorName=slice_by_indices"));
        OnlineColumnarGenerateRequest req = request(SHARED, false);
        assertEquals(Arrays.asList("2#q", "7#p", "2#p"), fused.generateColumnarResult(req).sharedFeatureValues().get("z"));
    }

    @Test public void sharedPositionsAndCandidatePositionsBroadcastAcrossGroups() {
        String expression = "get_seq_length(intersection(find_indices(a,now),find_indices(b,y)))";
        FeatureDagEngine fused = engine(String.format(CONFIG, feature("n", expression, true)), true, true);
        List<Map<String, List<?>>> rows = Arrays.<Map<String, List<?>>>asList(
                Collections.<String, List<?>>singletonMap("y", Collections.singletonList("p")),
                Collections.<String, List<?>>singletonMap("y", Collections.singletonList("q")));
        OnlineBatchGenerateRequest batch = new OnlineBatchGenerateRequest("b", Arrays.asList(
                new OnlineRequestGroup("first", shared(null, 7L), rows),
                new OnlineRequestGroup("missing", shared(null, null), rows),
                new OnlineRequestGroup("last", shared(null, 2L), rows)));
        List<?> values = fused.generateBatch(batch).groupResults().stream()
                .flatMap(group -> group.candidateFeatureValues().stream())
                .<Object>map(m -> m.get("n").get(0))
                .collect(Collectors.toList());
        assertEquals(Arrays.asList(2, 1, -1, -1, 0, 1), values);
    }

    @Test public void sharedSlicesAndNamedFeatureDefaultsStayOutsideTheFusion() {
        String config = String.format(CONFIG, String.join(",",
                feature("values", RIGHT, false),
                feature("z", "zip_concat(" + LEFT + "," + RIGHT + ")", false),
                feature("joined", "zip_concat(values," + RIGHT + ")", false)));
        FeatureDagEngine fused = engine(config, true, true);
        String plan = fused.describePhysicalPlan();
        assertEquals(1, lines(plan).filter(l -> l.contains("operatorName=slice_by_indices")).count());
        assertTrue(plan.contains("rewriteRuleId=sequence-zip"));
        OnlineColumnarGenerateRequest req = request(SHARED, true);
        assertEquals(engine(config, false, true).generateColumnarResult(req).candidateFeatureColumns(),
                fused.generateColumnarResult(req).candidateFeatureColumns());
    }

    @Test public void noDefaultReportsInvalidIndexAndDefaultRecoversOnlyTheBadCandidate() {
        String expr = "zip_concat(slice_by_indices(ts," + PAIR + ")," + RIGHT + ")";
        String config = String.format(CONFIG, feature("z", expr, false));
        Map<String, List<?>> times = shared(Arrays.asList(1L, 2L), null);
        OnlineColumnarGenerateRequest req = request(times, false);
        AtomicReference<ExecutionDiagnostics> diagnostics = new AtomicReference<ExecutionDiagnostics>();
        FeatureDagEngine fused = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .fusionEnabled(true).runtimeObserver(diagnostics::set).build());
        Map<String, List<?>> result = fused.generateColumnarResult(req).candidateFeatureColumns();
        assertEquals(Arrays.asList("bad-z"), result.get("z").get(0));
        assertEquals(Arrays.asList("2#q"), result.get("z").get(1));
        assertEquals(3, diagnostics.get().nodes().stream().mapToInt(n -> n.operatorFailureCount()).sum());
        assertEquals(1, diagnostics.get().fusedPhysicalNodeCount());
        String strict = config.replace(",\"dft\":\"bad-z\"", "");
        for (boolean enabled : Arrays.asList(false, true)) {
            FeatureDagEngine engine = engine(strict, enabled, false);
            FeatureGenerationException error = assertThrows(FeatureGenerationException.class, () -> engine.generateColumnarResult(req));
            assertTrue(error.getMessage(), error.getMessage().contains("candidate 0"));
            assertTrue(error.getMessage(), error.getMessage().contains("slice_by_indices"));
        }
    }
}
