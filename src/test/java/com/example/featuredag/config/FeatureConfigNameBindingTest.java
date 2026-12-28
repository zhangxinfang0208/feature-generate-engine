package com.example.featuredag.config;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.FeatureGenerationException;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.physical.ExecutionEnvironment;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 覆盖模型特征只按 name 绑定输入，raw_name 不再参与身份识别。 */
public final class FeatureConfigNameBindingTest {
    private static final String CONFIG = "{\n"
            + "  \"feature_set_name\": \"name-binding-test\",\n"
            + "  \"version\": \"1\",\n"
            + "  \"features\": [\n"
            + "    {\n"
            + "      \"name\": \"score\",\n"
            + "      \"raw_name\": \"legacy_score\",\n"
            + "      \"type\": \"INT\",\n"
            + "      \"definition_type\": \"BASE\",\n"
            + "      \"entity_scopes\": [\"USER\"]\n"
            + "    },\n"
            + "    {\n"
            + "      \"name\": \"score_plus_one\",\n"
            + "      \"type\": \"INT\",\n"
            + "      \"definition_type\": \"DERIVED\",\n"
            + "      \"expression\": \"add(score, 1)\",\n"
            + "      \"output_policy\": \"OUTPUT\",\n"
            + "      \"value_shape\": \"SCALAR\",\n"
            + "      \"entity_scopes\": [\"USER\"]\n"
            + "    }\n"
            + "  ]\n"
            + "}\n";

    @Test
    public void modelFeatureSourceBindingAlwaysUsesName() {
        MappedFeatureSet mapped = FeatureConfigMapper.map(
                FeatureConfigLoader.load(CONFIG), null, null);

        FeatureDefinition source = mapped.definitions().stream()
                .filter(definition -> definition.name().equals("score"))
                .findFirst()
                .get();

        assertEquals("score", source.sourceBinding());
    }

    @Test
    public void publicApiReadsNameAndIgnoresRawName() {
        FeatureDagEngine engine = FeatureDagEngine.init(
                CONFIG,
                InitOptions.builder()
                        .environment(ExecutionEnvironment.OFFLINE)
                        .planId("name-binding-plan")
                        .build());

        GenerateResult result = engine.generate(new OfflineGenerateRequest(
                "name-input",
                Jdk8Compat.<String, List<?>>mapOf("score", Jdk8Compat.listOf(41))));
        assertEquals(Jdk8Compat.listOf(42L), result.featureValues().get("score_plus_one"));

        FeatureGenerationException error = assertThrows(
                FeatureGenerationException.class,
                () -> engine.generate(new OfflineGenerateRequest(
                        "raw-name-input",
                        Jdk8Compat.<String, List<?>>mapOf("legacy_score", Jdk8Compat.listOf(41)))));
        assertTrue(error.getMessage().contains("Missing source feature: score"));
    }
}
