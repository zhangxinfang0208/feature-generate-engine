package com.example.featuredag.api;

import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.ExecutionDiagnostics;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class SequenceTransformFusionTest {
    private static final String PAIR = "Intersection(find_indices(a,x),find_indices(b,y))";
    private static final String LEFT = "slice_by_indices(a," + PAIR + ")";
    private static final String RIGHT = "slice_by_indices(b," + PAIR + ")";
    private static final String PREFIX = "zip_concat(" + LEFT + "," + RIGHT + ")";
    private static final String DELTA = "calc_delta_seq(slice_by_indices(ts," + PAIR
            + "),div(now,1000),{\\\"divisor\\\":3600,\\\"need_ceil\\\":1})";
    private static final String CONFIG = """
            {"feature_set_name":"seq","version":"1","features":[
              {"name":"a","definition_type":"BASE","type":"BIGINT","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"b","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"ts","definition_type":"BASE","type":"BIGINT","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"now","definition_type":"BASE","type":"BIGINT","entity_scopes":["USER"]},
              {"name":"x","definition_type":"BASE","type":"BIGINT","entity_scopes":["ITEM"]},
              {"name":"y","definition_type":"BASE","type":"STRING","entity_scopes":["ITEM"]},
              %s
            ]}
            """;
    private static final Map<String, List<?>> SHARED = Map.of("a", List.of(7L, 2L, 7L, 7L),
            "b", List.of("p", "q", "q", "p"), "ts", List.of(3600L, 7200L, 3601L, 7199L),
            "now", List.of(7200000L));

    private static String feature(String name, String expression, boolean count) {
        return """
                {"name":"%s","definition_type":"DERIVED","type":"%s","value_shape":"%s","dft":%s,"expression":"%s"}
                """.formatted(name, count ? "INT" : "STRING", count ? "SCALAR" : "SEQUENCE",
                count ? "-1" : "\"bad-" + name + "\"", expression);
    }

    private static String outputs() {
        return CONFIG.formatted(String.join(",",
                feature("n", "get_seq_length(" + PAIR.replace("Intersection","intersection") + ")", true),
                feature("z", "zip_concat(zip_concat(" + PREFIX + "," + LEFT + ")," + DELTA + ")", false),
                feature("z2", "zip_concat(" + PREFIX + "," + DELTA + ")", false),
                feature("shared", "zip_concat(zip_concat(a,b),ts)", false)));
    }

    private static FeatureDagEngine engine(String config, boolean fusion, boolean propagate) {
        return FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .fusionEnabled(fusion).propagateMissingInputs(propagate).build());
    }

    private static OnlineColumnarGenerateRequest request(Map<String,List<?>> shared, boolean missing) {
        return new OnlineColumnarGenerateRequest("r", shared, List.of("0","1","2","3","4"),
                Map.of("x", Arrays.asList(7L, 2L, 8L, 7L, missing ? null : 7L),
                        "y", List.of("p","q","q","p","q")));
    }

    @Test public void onlyCountConsumesExclusiveIntersectionAndKeepsBothPositionInputs() {
        var config = CONFIG.formatted(feature("n", "get_seq_length(" + PAIR + ")", true));
        var fused = engine(config, true, true);
        String plan = fused.describePhysicalPlan();
        assertTrue(plan.contains("rewriteRuleId=position-intersection-count"));
        assertEquals(2, plan.lines().filter(l -> l.contains("operatorName=find_indices")).count());
        assertFalse(engine(config, false, true).describePhysicalPlan().contains("SPECIALIZED/"));
        assertEquals(List.of(2, 1, 0, 2, -1),
                fused.generateColumnarResult(request(SHARED, true)).candidateFeatureColumns().get("n"));
        var registry = OperatorRegistry.standard();
        assertSame(registry.require("intersection"), registry.require("Intersection"));
        assertEquals(registry.batchKernelKind("intersection"), registry.batchKernelKind("Intersection"));
        assertFalse(registry.find("INTERSECTION").isPresent());
    }

    @Test public void sharedIntersectionAndPrefixRemainAvailableAndExclusiveWorkFuses() {
        var fused = engine(outputs(), true, true);
        String plan = fused.describePhysicalPlan();
        assertEquals(1, plan.lines().filter(l -> l.contains("rewriteRuleId=position-intersection")).count());
        assertFalse(plan.contains("position-intersection-count"));
        assertTrue(plan.contains("operatorName=get_seq_length"));
        assertTrue(plan.contains("rewriteRuleId=slice-delta"));
        assertTrue(plan.contains("rewriteRuleId=sequence-zip"));
        assertTrue(plan.lines().anyMatch(l -> l.contains("rewriteRuleId=sequence-zip")
                && l.contains("stage=REQUEST_SHARED")));
        var result = fused.generateColumnarResult(request(SHARED, true));
        assertEquals(List.of("7#p#7#1.0", "7#p#7#1.0"), result.candidateFeatureColumns().get("z").get(0));
        assertEquals(List.of("7#p#1.0", "7#p#1.0"), result.candidateFeatureColumns().get("z2").get(0));
        assertEquals(List.of(), result.candidateFeatureColumns().get("z").get(2));
        assertEquals(List.of("bad-z"), result.candidateFeatureColumns().get("z").get(4));
    }

    @Test public void groupedOnlinePreservesEmptyGroupsRepeatedKeysAndRowFailures() {
        var shortTimes = Map.<String,List<?>>of("a", SHARED.get("a"), "b", SHARED.get("b"),
                "ts", List.of(3600L, 3601L), "now", SHARED.get("now"));
        var candidates = List.of(Map.of("x", List.of(7L), "y", List.of("p")),
                Map.of("x", List.of(2L), "y", List.of("q")));
        var batch = new OnlineBatchGenerateRequest("b", List.of(
                new OnlineRequestGroup("short", shortTimes, candidates),
                new OnlineRequestGroup("empty", SHARED, List.of()),
                new OnlineRequestGroup("full", SHARED, candidates)));
        for (boolean propagate : List.of(false, true)) {
            var plain = engine(outputs(), false, propagate);
            var fused = engine(outputs(), true, propagate);
            var a = plain.generateBatch(batch).groupResults();
            var b = fused.generateBatch(batch).groupResults();
            assertEquals(a.size(), b.size());
            for (int i = 0; i < a.size(); i++) {
                assertEquals(a.get(i).executionId(), b.get(i).executionId());
                assertEquals(a.get(i).featureValues(), b.get(i).featureValues());
                assertEquals(a.get(i).candidateFeatureValues(), b.get(i).candidateFeatureValues());
            }
            assertEquals(List.of("bad-z"), b.getFirst().candidateFeatureValues().getFirst().get("z"));
            assertEquals(List.of("2#q#2#1.0"), b.getFirst().candidateFeatureValues().get(1).get("z"));
            for (var data : List.of(SHARED, shortTimes)) {
                var req = request(data, propagate);
                var expected = plain.generateColumnarResult(req);
                var actual = fused.generateColumnarResult(req);
                assertEquals(expected.sharedFeatureValues(), actual.sharedFeatureValues());
                assertEquals(expected.candidateFeatureColumns(), actual.candidateFeatureColumns());
            }
        }
    }

    @Test public void arbitraryIntersectionAndCustomDelimitersStayGeneric() {
        String config = CONFIG.formatted(String.join(",",
                feature("n", "get_seq_length(intersection(a,ts))", true),
                feature("z", "zip_concat(zip_concat(a,b,{\\\"delimiter\\\":\\\"/\\\"}),ts)", false)));
        var engine = engine(config, true, true);
        assertFalse(engine.describePhysicalPlan().contains("SPECIALIZED/"));
        assertEquals("7/p#3600",
                engine.generateColumnarResult(request(SHARED, false)).sharedFeatureValues().get("z").getFirst());
    }

    @Test public void repeatedAndOutOfOrderIndicesUseEachColumnsOwnPositions() {
        String config = CONFIG.formatted(feature("z",
                "zip_concat(slice_by_indices(a,[1,0,1]),slice_by_indices(b,[2,0,3]))", false));
        var fused = engine(config, true, false);
        String plan = fused.describePhysicalPlan();
        assertTrue(plan.contains("rewriteRuleId=sequence-zip"));
        assertFalse(plan.contains("operatorName=slice_by_indices"));
        var req = request(SHARED, false);
        assertEquals(List.of("2#q", "7#p", "2#p"), fused.generateColumnarResult(req).sharedFeatureValues().get("z"));
    }

    @Test public void sharedPositionsAndCandidatePositionsBroadcastAcrossGroups() {
        String expression = "get_seq_length(intersection(find_indices(a,now),find_indices(b,y)))";
        var fused = engine(CONFIG.formatted(feature("n", expression, true)), true, true);
        var rows = List.of(Map.of("y", List.of("p")), Map.of("y", List.of("q")));
        var batch = new OnlineBatchGenerateRequest("b", List.of(
                new OnlineRequestGroup("first", Map.of("a", SHARED.get("a"), "b", SHARED.get("b"),
                        "now", List.of(7L)), rows),
                new OnlineRequestGroup("missing", Map.of("a", SHARED.get("a"), "b", SHARED.get("b")), rows),
                new OnlineRequestGroup("last", Map.of("a", SHARED.get("a"), "b", SHARED.get("b"),
                        "now", List.of(2L)), rows)));
        var values = fused.generateBatch(batch).groupResults().stream()
                .flatMap(group -> group.candidateFeatureValues().stream()).map(m -> m.get("n").getFirst()).toList();
        assertEquals(List.of(2, 1, -1, -1, 0, 1), values);
    }

    @Test public void sharedSlicesAndNamedFeatureDefaultsStayOutsideTheFusion() {
        var config = CONFIG.formatted(String.join(",",
                feature("values", RIGHT, false),
                feature("z", "zip_concat(" + LEFT + "," + RIGHT + ")", false),
                feature("joined", "zip_concat(values," + RIGHT + ")", false)));
        var fused = engine(config, true, true);
        var plan = fused.describePhysicalPlan();
        assertEquals(1, plan.lines().filter(l -> l.contains("operatorName=slice_by_indices")).count());
        assertTrue(plan.contains("rewriteRuleId=sequence-zip"));
        var req = request(SHARED, true);
        assertEquals(engine(config, false, true).generateColumnarResult(req).candidateFeatureColumns(),
                fused.generateColumnarResult(req).candidateFeatureColumns());
    }

    @Test public void noDefaultReportsInvalidIndexAndDefaultRecoversOnlyTheBadCandidate() {
        String expr = "zip_concat(slice_by_indices(ts," + PAIR + ")," + RIGHT + ")";
        String config = CONFIG.formatted(feature("z", expr, false));
        var times = Map.<String,List<?>>of("a", SHARED.get("a"), "b", SHARED.get("b"), "ts", List.of(1L, 2L));
        var req = request(times, false);
        var diagnostics = new AtomicReference<ExecutionDiagnostics>();
        var fused = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .fusionEnabled(true).runtimeObserver(diagnostics::set).build());
        var result = fused.generateColumnarResult(req).candidateFeatureColumns();
        assertEquals(List.of("bad-z"), result.get("z").getFirst());
        assertEquals(List.of("2#q"), result.get("z").get(1));
        assertEquals(3, diagnostics.get().nodes().stream().mapToInt(n -> n.operatorFailureCount()).sum());
        assertEquals(1, diagnostics.get().fusedPhysicalNodeCount());
        String strict = config.replace(",\"dft\":\"bad-z\"", "");
        for (boolean enabled : List.of(false, true)) {
            var engine = engine(strict, enabled, false);
            var error = assertThrows(FeatureGenerationException.class, () -> engine.generateColumnarResult(req));
            assertTrue(error.getMessage(), error.getMessage().contains("candidate 0"));
            assertTrue(error.getMessage(), error.getMessage().contains("slice_by_indices"));
        }
    }
}
