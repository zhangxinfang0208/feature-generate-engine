package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 覆盖算子异常在公共 API 边界的默认值恢复与无默认值异常定位。 */
public final class DerivedFeatureOperatorFallbackTest {

    @Test
    public void publicOfflineBatchUsesDefaultForOnlyInvalidLogRow() {
        FeatureDagEngine engine = FeatureDagEngine.init(
                logConfig("\"dft\": 99.0,"),
                InitOptions.offline("operator-fallback-public"));

        OfflineBatchGenerateResult result = engine.generateBatch(
                new OfflineBatchGenerateRequest(
                        "public-batch",
                        Jdk8Compat.<Map<String, List<?>>>listOf(
                                Jdk8Compat.<String, List<?>>mapOf("score", Jdk8Compat.listOf(4.0)),
                                Jdk8Compat.<String, List<?>>mapOf("score", Jdk8Compat.listOf(0.0)),
                                Jdk8Compat.<String, List<?>>mapOf("score", Jdk8Compat.listOf(8.0)))));

        assertEquals(Jdk8Compat.listOf(2.0), result.rows().get(0).get("score_log"));
        assertEquals(Jdk8Compat.listOf(99.0), result.rows().get(1).get("score_log"));
        assertEquals(Jdk8Compat.listOf(3.0), result.rows().get(2).get("score_log"));
    }

    @Test
    public void noDefaultPreservesFeatureNameAndOriginalCause() {
        FeatureDagEngine engine = FeatureDagEngine.init(
                logConfig(""),
                InitOptions.offline("operator-no-default"));

        try {
            engine.generate(new OfflineGenerateRequest(
                    "invalid-log", Jdk8Compat.<String, List<?>>mapOf("score", Jdk8Compat.listOf(0.0))));
            fail("Expected FeatureGenerationException");
        } catch (FeatureGenerationException failure) {
            assertEquals("score_log", failure.featureName());
            assertTrue(rootCause(failure) instanceof IllegalArgumentException);
            assertEquals(
                    "log_base value must be greater than zero",
                    rootCause(failure).getMessage());
        }
    }

    static String logConfig(String defaultProperty) {
        return String.format(
                "{\n"
                        + "  \"feature_set_name\": \"operator-fallback-public\",\n"
                        + "  \"version\": \"1\",\n"
                        + "  \"features\": [\n"
                        + "    {\n"
                        + "      \"name\": \"score\",\n"
                        + "      \"raw_name\": \"score\",\n"
                        + "      \"type\": \"DOUBLE\",\n"
                        + "      \"definition_type\": \"BASE\",\n"
                        + "      \"value_shape\": \"SCALAR\",\n"
                        + "      \"entity_scopes\": [\"USER\"]\n"
                        + "    },\n"
                        + "    {\n"
                        + "      \"name\": \"score_log\",\n"
                        + "      \"store_name\": \"score_log\",\n"
                        + "      \"type\": \"DOUBLE\",\n"
                        + "      \"definition_type\": \"DERIVED\",\n"
                        + "      \"value_shape\": \"SCALAR\",\n"
                        + "      \"expression\": \"log_base(score, 2, 16)\",\n"
                        + "      %s\n"
                        + "      \"output_policy\": \"OUTPUT\"\n"
                        + "    }\n"
                        + "  ]\n"
                        + "}\n",
                defaultProperty);
    }

    private static Throwable rootCause(Throwable error) {
        Throwable result = error;
        while (result.getCause() != null) result = result.getCause();
        return result;
    }
}
