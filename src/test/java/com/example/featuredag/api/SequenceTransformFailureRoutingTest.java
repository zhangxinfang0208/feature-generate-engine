package com.example.featuredag.api;

import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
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
    private static final String CONFIG =
            "{\"feature_set_name\":\"routing\",\"version\":\"1\",\"features\":["
            + "{\"name\":\"a\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"b\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"ts\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"ia\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},"
            + "{\"name\":\"z\",\"definition_type\":\"DERIVED\",\"type\":\"%s\",\"value_shape\":\"%s\",\"dft\":%s,\"expression\":\"%s\"}"
            + "]}";
    // 命中下标 [0, 1]。只有请求级 ts 太短，两个候选自身的切片都合法。
    private static final Map<String, List<?>> SHORT = shared(Collections.singletonList(1));
    private static final List<Map<String, List<?>>> ROWS = Arrays.asList(
            Collections.singletonMap("ia", Arrays.asList(1, 2)), Collections.singletonMap("ia", Arrays.asList(4, 1)));

    private static Map<String, List<?>> shared(List<Integer> times) {
        Map<String, List<?>> values = new LinkedHashMap<>();
        values.put("a", Arrays.asList(1, 1));
        values.put("b", Arrays.asList(1, 1));
        values.put("ts", times);
        return Collections.unmodifiableMap(values);
    }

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
    private final Object columnarFallback;

    public SequenceTransformFailureRoutingTest(String rule, String expression, String type, String shape, Object dft) {
        this.rule = rule;
        this.config = String.format(CONFIG, type, shape, dft instanceof String ? "\"" + dft + "\"" : dft, expression);
        this.fallback = Collections.singletonMap("z", Collections.singletonList(dft));
        this.columnarFallback = "SEQUENCE".equals(shape) ? Collections.singletonList(dft) : dft;
    }

    private FeatureDagEngine engine(boolean fusion, boolean propagate) {
        FeatureDagEngine engine = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .fusionEnabled(fusion).propagateMissingInputs(propagate).build());
        assertEquals(fusion, Arrays.stream(engine.describePhysicalPlan().split("\n")).anyMatch(line ->
                line.contains("stage=CANDIDATE_BATCH") && line.contains("rewriteRuleId=" + rule + "}")));
        return engine;
    }

    private static OnlineColumnarGenerateRequest columns(boolean partial) {
        return new OnlineColumnarGenerateRequest("c", SHORT, Arrays.asList("1", "2"),
                Collections.singletonMap("ia", Arrays.asList(ROWS.get(0).get("ia"), partial ? null : ROWS.get(1).get("ia"))));
    }

    @Test public void singleRequestPreservesPerCandidateFallbackAcrossAllEncoders() {
        OnlineBatchGenerateRequest singleGroup = new OnlineBatchGenerateRequest("bg",
                Collections.singletonList(new OnlineRequestGroup("r", SHORT, ROWS)));
        for (boolean propagate : Arrays.asList(false, true)) {
            for (boolean fusion : Arrays.asList(false, true)) {
                FeatureDagEngine engine = engine(fusion, propagate);
                OnlineColumnarGenerateResult result = engine.generateColumnarResult(columns(false));
                assertTrue(result.sharedFeatureValues().isEmpty());
                assertEquals(
                        Collections.singletonMap("z", Arrays.asList(columnarFallback, columnarFallback)),
                        result.candidateFeatureColumns());
                GenerateResult batchGroup = engine.generateBatch(singleGroup).groupResults().get(0);
                for (GenerateResult rows : Arrays.asList(
                        engine.generate(new OnlineGenerateRequest("r", SHORT, ROWS)),
                        engine.generateColumnar(columns(false)),
                        batchGroup)) {
                    assertTrue(rows.featureValues().isEmpty());
                    assertEquals(Arrays.asList(fallback, fallback), rows.candidateFeatureValues());
                }
            }
        }
    }

    @Test public void partialMissingInputStillRequiresPerCandidateFallback() {
        for (boolean fusion : Arrays.asList(false, true)) {
            GenerateResult result = engine(fusion, true).generateColumnar(columns(true));
            assertTrue(result.featureValues().isEmpty());
            assertEquals(Arrays.asList(fallback, fallback), result.candidateFeatureValues());
        }
    }

    @Test public void groupedRequestsKeepFailureLocalToTheAffectedGroup() {
        Map<String, List<?>> valid = shared(Arrays.asList(1, 4));
        OnlineBatchGenerateRequest request = new OnlineBatchGenerateRequest("batch", Arrays.asList(
                new OnlineRequestGroup("short", SHORT, ROWS), new OnlineRequestGroup("valid", valid, ROWS)));
        List<GenerateResult> plain = engine(false, true).generateBatch(request).groupResults();
        List<GenerateResult> fused = engine(true, true).generateBatch(request).groupResults();
        assertEquals(Arrays.asList(fallback, fallback), plain.get(0).candidateFeatureValues());
        assertNotEquals(fallback, plain.get(plain.size() - 1).candidateFeatureValues().get(0));
        for (int group = 0; group < 2; group++) {
            assertEquals(plain.get(group).featureValues(), fused.get(group).featureValues());
            assertEquals(plain.get(group).candidateFeatureValues(), fused.get(group).candidateFeatureValues());
        }
    }
}
