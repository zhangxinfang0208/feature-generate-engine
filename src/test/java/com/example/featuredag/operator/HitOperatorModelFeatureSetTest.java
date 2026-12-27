package com.example.featuredag.operator;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public final class HitOperatorModelFeatureSetTest {
    @Test
    public void consumesAnonymousNestedIntermediateOperatorResult() {
        FeatureDagEngine engine = FeatureDagEngine.init(
                modelJson("hit(slice_by_indices(seq_kv, selected_indices), seq_key)", false),
                offlineOptions("hit-inline-intermediate"));
        Map<String, Object> first = event("a", 1);
        Map<String, Object> second = event("b", 2);
        Map<String, Object> third = event("a", 3);
        Map<String, Object> fourth = event("c", 4);

        GenerateResult result = engine.generate(new OfflineGenerateRequest(
                "inline-case",
                inputs(
                        Arrays.asList(first, second, third, fourth),
                        Arrays.asList(0, 2, 3),
                        Arrays.asList("a", "c"))));

        assertEquals(
                Arrays.asList(first, third, fourth),
                result.featureValues().get("hit_output"));
    }

    @Test
    public void executesNamedInternalIntermediateWithoutPublishingIt() {
        FeatureDagEngine engine = FeatureDagEngine.init(
                modelJson("hit(sliced_seq_kv, seq_key)", true),
                offlineOptions("hit-named-intermediate"));
        Map<String, Object> first = event("a", 1);
        Map<String, Object> second = event("b", 2);
        Map<String, Object> third = event("a", 3);

        GenerateResult result = engine.generate(new OfflineGenerateRequest(
                "internal-case",
                inputs(
                        Arrays.asList(first, second, third),
                        Arrays.asList(0, 1, 2),
                        Arrays.asList("a"))));

        assertEquals(
                Arrays.asList(first, third),
                result.featureValues().get("hit_output"));
        assertFalse(result.featureValues().containsKey("sliced_seq_kv"));
    }

    @Test
    public void supportsNamedArgumentsInModelExpression() {
        assertEquals(
                Arrays.asList("seq_kv", "seq_key"),
                OperatorRegistry.standard().require("hit").parameterNames());
        FeatureDagEngine engine = FeatureDagEngine.init(
                modelJson(
                        "hit(seq_kv=slice_by_indices(seq_kv, selected_indices), seq_key=seq_key)",
                        false),
                offlineOptions("hit-named-arguments"));
        Map<String, Object> first = event("a", 1);
        Map<String, Object> second = event("b", 2);

        GenerateResult result = engine.generate(new OfflineGenerateRequest(
                "named-argument-case",
                inputs(
                        Arrays.asList(first, second),
                        Arrays.asList(0, 1),
                        Arrays.asList("b"))));

        assertEquals(
                Arrays.asList(second),
                result.featureValues().get("hit_output"));
    }

    private static String modelJson(String outputExpression, boolean namedIntermediate) {
        String intermediate = namedIntermediate
                ? ",{\n"
                        + "  \"name\": \"sliced_seq_kv\",\n"
                        + "  \"type\": \"EVENT_SEQUENCE\",\n"
                        + "  \"definition_type\": \"DERIVED\",\n"
                        + "  \"expression\": \"slice_by_indices(seq_kv, selected_indices)\",\n"
                        + "  \"value_shape\": \"SEQUENCE\",\n"
                        + "  \"output_policy\": \"INTERNAL_ONLY\"\n"
                        + "}\n"
                : "";
        return String.format(
                "{\n"
                        + "  \"feature_set_name\": \"hit-model-test\",\n"
                        + "  \"version\": \"1.0\",\n"
                        + "  \"features\": [\n"
                        + "    {\n"
                        + "      \"name\": \"seq_kv\",\n"
                        + "      \"raw_name\": \"seq_kv\",\n"
                        + "      \"type\": \"EVENT_SEQUENCE\",\n"
                        + "      \"definition_type\": \"BASE\",\n"
                        + "      \"value_shape\": \"SEQUENCE\",\n"
                        + "      \"entity_scopes\": [\"USER\"]\n"
                        + "    },\n"
                        + "    {\n"
                        + "      \"name\": \"selected_indices\",\n"
                        + "      \"raw_name\": \"selected_indices\",\n"
                        + "      \"type\": \"INT\",\n"
                        + "      \"definition_type\": \"BASE\",\n"
                        + "      \"value_shape\": \"SEQUENCE\",\n"
                        + "      \"entity_scopes\": [\"USER\"]\n"
                        + "    },\n"
                        + "    {\n"
                        + "      \"name\": \"seq_key\",\n"
                        + "      \"raw_name\": \"seq_key\",\n"
                        + "      \"type\": \"STRING\",\n"
                        + "      \"definition_type\": \"BASE\",\n"
                        + "      \"value_shape\": \"SEQUENCE\",\n"
                        + "      \"entity_scopes\": [\"USER\"]\n"
                        + "    }\n"
                        + "    %s,\n"
                        + "    {\n"
                        + "      \"name\": \"hit_output\",\n"
                        + "      \"type\": \"EVENT_SEQUENCE\",\n"
                        + "      \"definition_type\": \"DERIVED\",\n"
                        + "      \"expression\": \"%s\",\n"
                        + "      \"value_shape\": \"SEQUENCE\",\n"
                        + "      \"output_policy\": \"OUTPUT\",\n"
                        + "      \"order\": 1\n"
                        + "    }\n"
                        + "  ]\n"
                        + "}\n",
                intermediate,
                outputExpression);
    }

    private static InitOptions offlineOptions(String planId) {
        return InitOptions.builder()
                .environment(ExecutionEnvironment.OFFLINE)
                .planId(planId)
                .build();
    }

    private static Map<String, List<?>> inputs(
            List<Map<String, Object>> events,
            List<Integer> indices,
            List<String> keys) {
        Map<String, List<?>> values = new LinkedHashMap<String, List<?>>();
        values.put("seq_kv", events);
        values.put("selected_indices", indices);
        values.put("seq_key", keys);
        return values;
    }

    private static Map<String, Object> event(String key, int value) {
        Map<String, Object> event = new LinkedHashMap<String, Object>();
        event.put("key", key);
        event.put("value", Integer.valueOf(value));
        return event;
    }
}
