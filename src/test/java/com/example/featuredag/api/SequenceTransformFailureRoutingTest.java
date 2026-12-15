package com.example.featuredag.api;

import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** 请求级失败传到 ITEM 算子时，校验默认值所在的 Map 和候选行数。 */
@RunWith(Parameterized.class)
public class SequenceTransformFailureRoutingTest {
    private static final String POS = "intersection(find_indices(a,1),find_indices(b,1))";
    private static final String ITEM = "slice_by_indices(ia," + POS + ")";
    private static final String SHARED = "slice_by_indices(ts," + POS + ")";
    private static final String JOIN = "intersection(find_indices(ia,1),find_indices(" + SHARED + ",1))";
    private static final String CONFIG = """
            {"feature_set_name":"routing","version":"1","features":[
              {"name":"a","definition_type":"BASE","type":"INT","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"b","definition_type":"BASE","type":"INT","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"ts","definition_type":"BASE","type":"INT","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"ia","definition_type":"BASE","type":"INT","value_shape":"SEQUENCE","entity_scopes":["ITEM"]},
              {"name":"z","definition_type":"DERIVED","type":"%s","value_shape":"%s","dft":%s,"expression":"%s"}
            ]}
            """;
    // 命中下标 [0, 1]。只有请求级 ts 太短，两个候选自身的切片都合法。
    private static final Map<String, List<?>> SHORT = Map.of(
            "a", List.of(1, 1), "b", List.of(1, 1), "ts", List.of(1));
    private static final List<Map<String, List<?>>> ROWS = List.of(
            Map.of("ia", List.of(1, 2)), Map.of("ia", List.of(4, 1)));

    @Parameterized.Parameters(name = "{0}")
    public static Object[][] cases() {
        return new Object[][] {
                {"sequence-zip", "zip_concat(" + ITEM + "," + SHARED + ")", "STRING", "SEQUENCE", "bad"},
                {"slice-delta", "calc_delta_seq(" + ITEM + ",first_element(" + SHARED + "))", "DOUBLE", "SEQUENCE", -1.0},
                {"position-intersection", JOIN, "INT", "SEQUENCE", -1},
                {"position-intersection-count", "get_seq_length(" + JOIN + ")", "INT", "SCALAR", -1}
        };
    }

    private final String rule;
    private final String config;
    private final Map<String, List<?>> fallback;

    public SequenceTransformFailureRoutingTest(String rule, String expression, String type, String shape, Object dft) {
        this.rule = rule;
        this.config = CONFIG.formatted(type, shape, dft instanceof String ? "\"" + dft + "\"" : dft, expression);
        this.fallback = Map.of("z", List.of(dft));
    }

    private FeatureDagEngine engine(boolean fusion, boolean propagate) {
        var engine = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .fusionEnabled(fusion).propagateMissingInputs(propagate).build());
        assertEquals(fusion, engine.describePhysicalPlan().lines().anyMatch(line ->
                line.contains("stage=CANDIDATE_BATCH") && line.contains("rewriteRuleId=" + rule + "}")));
        return engine;
    }

    private static OnlineColumnarGenerateRequest columns(boolean partial) {
        return new OnlineColumnarGenerateRequest("c", SHORT, List.of("1", "2"),
                Map.of("ia", Arrays.asList(ROWS.getFirst().get("ia"), partial ? null : ROWS.getLast().get("ia"))));
    }

    @Test public void singleRequestPreservesSharedFallbackAcrossAllEncoders() {
        for (boolean propagate : List.of(false, true)) {
            for (boolean fusion : List.of(false, true)) {
                var engine = engine(fusion, propagate);
                var result = engine.generateColumnarResult(columns(false));
                assertEquals(fallback, result.sharedFeatureValues());
                assertTrue(result.candidateFeatureColumns().isEmpty());
                for (var rows : List.of(engine.generate(new OnlineGenerateRequest("r", SHORT, ROWS)),
                        engine.generateColumnar(columns(false)))) {
                    assertEquals(fallback, rows.featureValues());
                    assertEquals(List.of(Map.of(), Map.of()), rows.candidateFeatureValues());
                }
            }
        }
    }

    @Test public void partialMissingInputStillRequiresPerCandidateFallback() {
        for (boolean fusion : List.of(false, true)) {
            var result = engine(fusion, true).generateColumnar(columns(true));
            assertTrue(result.featureValues().isEmpty());
            assertEquals(List.of(fallback, fallback), result.candidateFeatureValues());
        }
    }

    @Test public void groupedRequestsKeepFailureLocalToTheAffectedGroup() {
        var valid = Map.<String, List<?>>of("a", List.of(1, 1), "b", List.of(1, 1), "ts", List.of(1, 4));
        var request = new OnlineBatchGenerateRequest("batch", List.of(
                new OnlineRequestGroup("short", SHORT, ROWS), new OnlineRequestGroup("valid", valid, ROWS)));
        var plain = engine(false, true).generateBatch(request).groupResults();
        var fused = engine(true, true).generateBatch(request).groupResults();
        assertEquals(List.of(fallback, fallback), plain.getFirst().candidateFeatureValues());
        assertNotEquals(fallback, plain.getLast().candidateFeatureValues().getFirst());
        for (int group = 0; group < 2; group++) {
            assertEquals(plain.get(group).featureValues(), fused.get(group).featureValues());
            assertEquals(plain.get(group).candidateFeatureValues(), fused.get(group).candidateFeatureValues());
        }
    }
}
