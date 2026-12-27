package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.runtime.RuntimeNodeExecutionException;

import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 覆盖 Runtime Batch 算子失败到目标特征集合的规划期关联与公共异常传播。 */
public final class RuntimeFailureFeatureAssociationTest {

    @Test
    public void offlineBatchPreservesLegacyFeatureNameForUniqueTarget() {
        FeatureDagEngine engine = FeatureDagEngine.init(
                uniqueTargetConfig(), InitOptions.offline("runtime-failure-unique"));

        FeatureGenerationException failure = assertThrows(
                FeatureGenerationException.class,
                () -> engine.generateBatch(new OfflineBatchGenerateRequest(
                        "offline-unique",
                        Jdk8Compat.<Map<String, List<?>>>listOf(scoreRow(4.0), scoreRow(0.0)))));

        assertEquals("score_log", failure.featureName());
        assertEquals(Jdk8Compat.listOf("score_log"), failure.featureNames());
        assertTrue(failure.getMessage().contains("offline batch row 1"));
        assertTrue(failure.getCause() instanceof RuntimeNodeExecutionException);
        RuntimeNodeExecutionException nodeFailure =
                (RuntimeNodeExecutionException) failure.getCause();
        assertEquals(Jdk8Compat.listOf("score_log"), nodeFailure.affectedFeatureNames());
        assertTrue(nodeFailure.physicalNodeId().contains(":operator"));
    }

    @Test
    public void offlineBatchReportsEveryTargetOfSharedOperator() {
        FeatureDagEngine engine = FeatureDagEngine.init(
                sharedTargetConfig(), InitOptions.offline("runtime-failure-shared"));

        FeatureGenerationException failure = assertThrows(
                FeatureGenerationException.class,
                () -> engine.generateBatch(new OfflineBatchGenerateRequest(
                        "offline-shared",
                        Jdk8Compat.<Map<String, List<?>>>listOf(scoreRow(4.0), scoreRow(0.0)))));

        assertNull(failure.featureName());
        assertEquals(Jdk8Compat.listOf("score_log_a", "score_log_b"), failure.featureNames());
        assertTrue(failure.getMessage().contains(
                "features=[score_log_a, score_log_b]"));
        assertTrue(failure.getMessage().contains("Operator log_base failed"));
        assertTrue(failure.getMessage().contains("offline batch row 1"));
        assertTrue(failure.getCause() instanceof RuntimeNodeExecutionException);
        RuntimeNodeExecutionException nodeFailure =
                (RuntimeNodeExecutionException) failure.getCause();
        assertEquals(failure.featureNames(), nodeFailure.affectedFeatureNames());
    }

    @Test
    public void onlineBatchKeepsGroupAndCandidateLocationWithAffectedTargets() {
        FeatureDagEngine engine = FeatureDagEngine.init(
                sharedTargetConfig(), InitOptions.online("runtime-failure-online"));
        OnlineBatchGenerateRequest request = new OnlineBatchGenerateRequest(
                "online-shared",
                Jdk8Compat.listOf(
                        new OnlineRequestGroup(
                                "group-0",
                                Jdk8Compat.<String, List<?>>mapOf(),
                                Jdk8Compat.<Map<String, List<?>>>listOf(scoreRow(4.0))),
                        new OnlineRequestGroup(
                                "group-1",
                                Jdk8Compat.<String, List<?>>mapOf(),
                                Jdk8Compat.<Map<String, List<?>>>listOf(scoreRow(2.0), scoreRow(0.0)))));

        FeatureGenerationException failure = assertThrows(
                FeatureGenerationException.class,
                () -> engine.generateBatch(request));

        assertEquals(Jdk8Compat.listOf("score_log_a", "score_log_b"), failure.featureNames());
        assertTrue(failure.getMessage().contains(
                "online batch group 1 (group-1), candidate 1"));
    }

    private static Map<String, List<?>> scoreRow(double score) {
        return Jdk8Compat.<String, List<?>>mapOf("score", Jdk8Compat.listOf(score));
    }

    private static String uniqueTargetConfig() {
        return ""
                + "{\n"
                + "  \"feature_set_name\": \"runtime-failure-unique\",\n"
                + "  \"version\": \"1\",\n"
                + "  \"features\": [\n"
                + "    {\n"
                + "      \"name\": \"score\",\n"
                + "      \"raw_name\": \"score\",\n"
                + "      \"type\": \"DOUBLE\",\n"
                + "      \"definition_type\": \"BASE\",\n"
                + "      \"value_shape\": \"SCALAR\",\n"
                + "      \"entity_scopes\": [\"ITEM\"]\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"score_log\",\n"
                + "      \"store_name\": \"score_log\",\n"
                + "      \"type\": \"DOUBLE\",\n"
                + "      \"definition_type\": \"DERIVED\",\n"
                + "      \"value_shape\": \"SCALAR\",\n"
                + "      \"expression\": \"log_base(score, 2, 16)\",\n"
                + "      \"output_policy\": \"OUTPUT\",\n"
                + "      \"entity_scopes\": [\"ITEM\"]\n"
                + "    }\n"
                + "  ]\n"
                + "}\n";
    }

    private static String sharedTargetConfig() {
        return ""
                + "{\n"
                + "  \"feature_set_name\": \"runtime-failure-shared\",\n"
                + "  \"version\": \"1\",\n"
                + "  \"features\": [\n"
                + "    {\n"
                + "      \"name\": \"score\",\n"
                + "      \"raw_name\": \"score\",\n"
                + "      \"type\": \"DOUBLE\",\n"
                + "      \"definition_type\": \"BASE\",\n"
                + "      \"value_shape\": \"SCALAR\",\n"
                + "      \"entity_scopes\": [\"ITEM\"]\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"score_log_a\",\n"
                + "      \"store_name\": \"score_log_a\",\n"
                + "      \"type\": \"DOUBLE\",\n"
                + "      \"definition_type\": \"DERIVED\",\n"
                + "      \"value_shape\": \"SCALAR\",\n"
                + "      \"expression\": \"log_base(score, 2, 16)\",\n"
                + "      \"output_policy\": \"OUTPUT\",\n"
                + "      \"order\": 1,\n"
                + "      \"entity_scopes\": [\"ITEM\"]\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"score_log_b\",\n"
                + "      \"store_name\": \"score_log_b\",\n"
                + "      \"type\": \"DOUBLE\",\n"
                + "      \"definition_type\": \"DERIVED\",\n"
                + "      \"value_shape\": \"SCALAR\",\n"
                + "      \"expression\": \"log_base(score, 2, 16)\",\n"
                + "      \"output_policy\": \"OUTPUT\",\n"
                + "      \"order\": 2,\n"
                + "      \"entity_scopes\": [\"ITEM\"]\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"score_plus_one\",\n"
                + "      \"store_name\": \"score_plus_one\",\n"
                + "      \"type\": \"DOUBLE\",\n"
                + "      \"definition_type\": \"DERIVED\",\n"
                + "      \"value_shape\": \"SCALAR\",\n"
                + "      \"expression\": \"add(score, 1)\",\n"
                + "      \"output_policy\": \"OUTPUT\",\n"
                + "      \"order\": 3,\n"
                + "      \"entity_scopes\": [\"ITEM\"]\n"
                + "    }\n"
                + "  ]\n"
                + "}\n";
    }
}
