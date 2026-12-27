package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import org.junit.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/** 覆盖模型配置中 DERIVED dft 对 null/空结果的统一单条与批量语义。 */
public class DerivedFeatureDefaultValueTest {

    @Test
    public void offlineDefaultFillsNullBlankAndEmptySequenceAndPropagatesDownstream() {
        FeatureDagEngine engine = FeatureDagEngine.init(
                defaultValueConfig(), InitOptions.offline("derived-default-offline"));

        GenerateResult nullAndEmpty = engine.generate(new OfflineGenerateRequest(
                "offline-null-empty", row(null, Jdk8Compat.<Object>listOf())));
        assertFallbackValues(nullAndEmpty.featureValues());
        assertNull(nullAndEmpty.featureValues().get("without_default").get(0));

        GenerateResult blank = engine.generate(new OfflineGenerateRequest(
                "offline-blank", row("", Jdk8Compat.<Object>listOf())));
        assertFallbackValues(blank.featureValues());
        assertEquals(Jdk8Compat.listOf(""), blank.featureValues().get("without_default"));

        GenerateResult present = engine.generate(new OfflineGenerateRequest(
                "offline-present", row("actual", Jdk8Compat.listOf("actual-item"))));
        assertEquals(Jdk8Compat.listOf("actual"), present.featureValues().get("scalar_with_default"));
        assertEquals(
                Jdk8Compat.listOf("actual-item"),
                present.featureValues().get("sequence_with_default"));
        assertEquals(
                Jdk8Compat.listOf("actual-item"),
                present.featureValues().get("sequence_without_default"));
        assertEquals(Jdk8Compat.listOf(1), present.featureValues().get("fallback_sequence_length"));

        GenerateResult truncated = engine.generate(new OfflineGenerateRequest(
                "offline-truncated",
                row("actual", Jdk8Compat.listOf("one", "two", "three", "four", "five"))));
        assertEquals(
                Jdk8Compat.listOf("one", "two", "three", "four"),
                truncated.featureValues().get("sequence_with_default"));
    }

    @Test
    public void offlineAndOnlineBatchApplyDefaultPerRowAndCandidate() {
        List<Map<String, List<?>>> rows = Jdk8Compat.<Map<String, List<?>>>listOf(
                row(null, Jdk8Compat.<Object>listOf()),
                row("", Jdk8Compat.<Object>listOf()),
                row("actual", Jdk8Compat.listOf("actual-item")));

        FeatureDagEngine offline = FeatureDagEngine.init(
                defaultValueConfig(), InitOptions.offline("derived-default-offline-batch"));
        OfflineBatchGenerateResult offlineResult = offline.generateBatch(
                new OfflineBatchGenerateRequest("offline-batch", rows));
        assertFallbackValues(offlineResult.rows().get(0));
        assertFallbackValues(offlineResult.rows().get(1));
        assertEquals(
                Jdk8Compat.listOf("actual"),
                offlineResult.rows().get(2).get("scalar_with_default"));
        assertEquals(
                Jdk8Compat.listOf("actual-item"),
                offlineResult.rows().get(2).get("sequence_with_default"));

        FeatureDagEngine online = FeatureDagEngine.init(
                defaultValueConfig(), InitOptions.online("derived-default-online"));
        GenerateResult onlineResult = online.generate(new OnlineGenerateRequest(
                "online-candidates", Jdk8Compat.<String, List<?>>mapOf(), rows));
        assertFallbackValues(onlineResult.candidateFeatureValues().get(0));
        assertFallbackValues(onlineResult.candidateFeatureValues().get(1));
        assertEquals(
                Jdk8Compat.listOf("actual"),
                onlineResult.candidateFeatureValues().get(2).get("scalar_with_default"));

        OnlineBatchGenerateResult groupedResult = online.generateBatch(
                new OnlineBatchGenerateRequest(
                        "online-groups",
                        Jdk8Compat.listOf(
                                new OnlineRequestGroup(
                                        "group-0", Jdk8Compat.<String, List<?>>mapOf(), rows.subList(0, 2)),
                                new OnlineRequestGroup(
                                        "group-1", Jdk8Compat.<String, List<?>>mapOf(), rows.subList(2, 3)))));
        assertFallbackValues(
                groupedResult.groupResults().get(0).candidateFeatureValues().get(0));
        assertFallbackValues(
                groupedResult.groupResults().get(0).candidateFeatureValues().get(1));
        assertEquals(
                Jdk8Compat.listOf("actual"),
                groupedResult.groupResults().get(1).candidateFeatureValues().get(0)
                        .get("scalar_with_default"));
    }

    @Test
    public void calculationExceptionUsesDerivedDefault() {
        String config = "{\n"
                + "  \"feature_set_name\": \"derived-default-error\",\n"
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
                + "      \"type\": \"DOUBLE\",\n"
                + "      \"definition_type\": \"DERIVED\",\n"
                + "      \"value_shape\": \"SCALAR\",\n"
                + "      \"expression\": \"log_base(score, 2, 16)\",\n"
                + "      \"dft\": 99.0,\n"
                + "      \"output_policy\": \"OUTPUT\"\n"
                + "    }\n"
                + "  ]\n"
                + "}\n";
        FeatureDagEngine engine = FeatureDagEngine.init(
                config, InitOptions.offline("derived-default-error"));

        GenerateResult result = engine.generate(new OfflineGenerateRequest(
                "error-case", Jdk8Compat.<String, List<?>>mapOf("score", Jdk8Compat.listOf(0.0))));
        assertEquals(Jdk8Compat.listOf(99.0), result.featureValues().get("score_log"));
    }

    private static void assertFallbackValues(Map<String, List<?>> values) {
        assertEquals(Jdk8Compat.listOf("fallback"), values.get("scalar_with_default"));
        assertEquals(
                Jdk8Compat.listOf("fallback-item"),
                values.get("sequence_with_default"));
        assertEquals(
                Jdk8Compat.<Object>listOf(),
                values.get("sequence_without_default"));
        // sequence_with_default 是下游输入，证明默认值在特征边界生效而非仅改写最终编码。
        assertEquals(Jdk8Compat.listOf(1), values.get("fallback_sequence_length"));
    }

    private static Map<String, List<?>> row(Object scalar, List<?> sequence) {
        Map<String, List<?>> values = new LinkedHashMap<String, List<?>>();
        List<Object> scalarValues = new ArrayList<Object>(1);
        scalarValues.add(scalar);
        values.put("scalar_source", scalarValues);
        values.put("sequence_source", sequence);
        return values;
    }

    private static String defaultValueConfig() {
        return "{\n"
                + "  \"feature_set_name\": \"derived-default-values\",\n"
                + "  \"version\": \"1\",\n"
                + "  \"features\": [\n"
                + "    {\n"
                + "      \"name\": \"scalar_source\",\n"
                + "      \"raw_name\": \"scalar_source\",\n"
                + "      \"type\": \"STRING\",\n"
                + "      \"definition_type\": \"BASE\",\n"
                + "      \"value_shape\": \"SCALAR\",\n"
                + "      \"entity_scopes\": [\"ITEM\"]\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"sequence_source\",\n"
                + "      \"raw_name\": \"sequence_source\",\n"
                + "      \"type\": \"STRING\",\n"
                + "      \"definition_type\": \"BASE\",\n"
                + "      \"value_shape\": \"SEQUENCE\",\n"
                + "      \"entity_scopes\": [\"ITEM\"]\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"scalar_with_default\",\n"
                + "      \"store_name\": \"scalar_with_default\",\n"
                + "      \"type\": \"STRING\",\n"
                + "      \"definition_type\": \"DERIVED\",\n"
                + "      \"value_shape\": \"SCALAR\",\n"
                + "      \"expression\": \"scalar_source\",\n"
                + "      \"dft\": \"fallback\",\n"
                + "      \"output_policy\": \"OUTPUT\",\n"
                + "      \"order\": 1\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"without_default\",\n"
                + "      \"store_name\": \"without_default\",\n"
                + "      \"type\": \"STRING\",\n"
                + "      \"definition_type\": \"DERIVED\",\n"
                + "      \"value_shape\": \"SCALAR\",\n"
                + "      \"expression\": \"scalar_source\",\n"
                + "      \"dft\": null,\n"
                + "      \"output_policy\": \"OUTPUT\",\n"
                + "      \"order\": 2\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"sequence_with_default\",\n"
                + "      \"store_name\": \"sequence_with_default\",\n"
                + "      \"type\": \"STRING\",\n"
                + "      \"definition_type\": \"DERIVED\",\n"
                + "      \"value_shape\": \"SEQUENCE\",\n"
                + "      \"seq_max_length\": 4,\n"
                + "      \"expression\": \"sequence_source\",\n"
                + "      \"dft\": \"fallback-item\",\n"
                + "      \"output_policy\": \"OUTPUT\",\n"
                + "      \"order\": 3\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"sequence_without_default\",\n"
                + "      \"store_name\": \"sequence_without_default\",\n"
                + "      \"type\": \"STRING\",\n"
                + "      \"definition_type\": \"DERIVED\",\n"
                + "      \"value_shape\": \"SEQUENCE\",\n"
                + "      \"seq_max_length\": 4,\n"
                + "      \"expression\": \"sequence_source\",\n"
                + "      \"dft\": null,\n"
                + "      \"output_policy\": \"OUTPUT\",\n"
                + "      \"order\": 4\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"fallback_sequence_length\",\n"
                + "      \"store_name\": \"fallback_sequence_length\",\n"
                + "      \"type\": \"INT\",\n"
                + "      \"definition_type\": \"DERIVED\",\n"
                + "      \"value_shape\": \"SCALAR\",\n"
                + "      \"expression\": \"get_seq_length(sequence_with_default)\",\n"
                + "      \"dft\": -1,\n"
                + "      \"output_policy\": \"OUTPUT\",\n"
                + "      \"order\": 5\n"
                + "    }\n"
                + "  ]\n"
                + "}\n";
    }
}
