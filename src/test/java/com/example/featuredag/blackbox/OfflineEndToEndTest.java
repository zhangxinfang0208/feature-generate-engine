package com.example.featuredag.blackbox;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineBatchGenerateRequest;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.example.featuredag.blackbox.ExternalGoldenCasesVerifier.assertValues;
import static java.util.Collections.singletonList;
import static org.junit.Assert.assertEquals;

/** 与外部调用方共用原始模型、输入和逐字段期望值。 */
public class OfflineEndToEndTest {
    private static final Path RESOURCES = Paths.get("src/test/resources");
    private static final Path DATA = RESOURCES.resolve("external-golden-cases");

    @Test
    public void recommendationMatchesSingleAndBatchGoldenValues() throws IOException {
        ExternalGoldenCasesVerifier.verify(DATA.resolve("recommendation-model-feature-set.json"),
                DATA.resolve("recommendation-offline-cases.json"));
    }

    @Test
    public void advertisingMatchesSingleAndBatchGoldenValues() throws IOException {
        ExternalGoldenCasesVerifier.verify(DATA.resolve("advertising-model-feature-set.json"),
                DATA.resolve("advertising-offline-cases.json"));
    }

    @Test
    public void businessModelKeepsRatesTimeGapsAndItemCountsAlignedWhenTargetsChange() throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode sample = mapper.readTree(RESOURCES.resolve(
                "model-feature-set-business-comprehensive-sample-input.json").toFile());
        Map<String, List<?>> original = mapper.convertValue(sample.required("row_values"),
                new TypeReference<Map<String, List<?>>>() {});
        Map<String, List<?>> changed = new LinkedHashMap<>(original);
        changed.put("click_media_seq", Arrays.asList("M1", "M2", "M2", "M3", "M2"));
        changed.put("target_app_category", singletonList("游戏"));

        // M1 曝光 3 次，点击由 3 次变为 1 次。分母加 0.000001 后乘千并截断。
        Map<String, List<?>> expected = new LinkedHashMap<>();
        expected.put("case1_media_ctr", singletonList(999L));
        expected.put("case2_ecommerce_click_concat", Arrays.asList(
                "itemA#I1#电商#1.0", "itemA#I1#电商#3.0", "itemB#I3#电商#4.0"));
        expected.put("case2_ecommerce_conversion_concat", Arrays.asList(
                "itemA#I1#电商#purchase#2.0", "itemA#I1#电商#signup#4.0", "itemC#I1#电商#purchase#5.0"));
        expected.put("case3_target_category_click_item_strength", Arrays.asList("itemA#2", "itemB#1"));
        expected.put("case3_target_item_click_count", singletonList(2));
        expected.put("boundary_manual_click_item_slice", Arrays.asList("itemB", "itemA", "itemA", "itemA"));
        expected.put("boundary_nested_arithmetic", singletonList(8));
        expected.put("boundary_deep_all_operators", singletonList(6L));
        Map<String, List<?>> changedExpected = new LinkedHashMap<>(expected);
        changedExpected.put("case1_media_ctr", singletonList(333L));
        changedExpected.put("case3_target_category_click_item_strength", singletonList("itemX#1"));
        changedExpected.put("case3_target_item_click_count", singletonList(0));

        FeatureDagEngine engine = FeatureDagEngine.init(
                RESOURCES.resolve("model-feature-set-business-comprehensive.json"),
                InitOptions.builder().environment(ExecutionEnvironment.OFFLINE)
                        .targetFeatures(expected.keySet()).build());
        assertValues("business/single", expected, engine.generate(new OfflineGenerateRequest(
                sample.required("execution_id").asText(), original)).featureValues());
        List<Map<String, List<?>>> results = engine.generateBatch(new OfflineBatchGenerateRequest(
                "business", Arrays.asList(original, changed, original))).rows();
        assertEquals(3, results.size());
        assertValues("business/original", expected, results.get(0));
        assertValues("business/changed", changedExpected, results.get(1));
        assertValues("business/repeated", expected, results.get(2));
    }
}
