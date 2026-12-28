package com.example.featuredag.config;

import com.example.featuredag.internal.Jdk8Compat;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class FeatureConfigLoader {
    private static final Set<String> TOP_LEVEL_PROPERTIES = Jdk8Compat.setOf(
            "features", "feature_set_name", "version");
    private static final Set<String> FEATURE_PROPERTIES = Jdk8Compat.setOf(
            "name",
            "raw_name",
            "store_name",
            "type",
            "definition_type",
            "expression",
            "output_policy",
            "dft",
            "to_use",
            "order",
            "is_feedback",
            "entity_scopes",
            "value_shape",
            "seq_max_length",
            "description");
    private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private FeatureConfigLoader() {}

    public static FeatureSetConfig load(String json) {
        if (json == null || Jdk8Compat.isBlank(json)) {
            throw new IllegalArgumentException("Feature config JSON must not be blank");
        }
        try {
            FeatureSetConfig config = OBJECT_MAPPER.readValue(json, FeatureSetConfig.class);
            if (config.additionalProperties().containsKey("derivedFeatures")) {
                throw new IllegalArgumentException(
                        "Obsolete top-level property derivedFeatures is not supported; use features");
            }
            rejectLikelyTypos(
                    config.additionalProperties(), TOP_LEVEL_PROPERTIES, "top-level");
            // getter 返回防御性快照；每层循环只取一次，避免重复复制整个列表。
            List<FeatureConfig> features = config.features();
            for (int index = 0; index < features.size(); index++) {
                FeatureConfig feature = features.get(index);
                if (feature == null) {
                    throw new IllegalArgumentException(
                            "features[" + index + "] must not be null");
                }
                // to_use=false 的条目不进入 DAG 定义映射；加载层也不对其
                // 扩展字段或实体域施加进一步约束，仅保留 DTO 供映射层记录禁用名。
                if (Boolean.FALSE.equals(feature.toUse())) continue;
                List<String> entityScopes = feature.entityScopes();
                for (int scopeIndex = 0; scopeIndex < entityScopes.size(); scopeIndex++) {
                    if (entityScopes.get(scopeIndex) == null) {
                        throw new IllegalArgumentException(
                                "features[" + index + "].entity_scopes[" + scopeIndex
                                        + "] must not be null");
                    }
                }
                rejectLikelyTypos(
                        feature.additionalProperties(),
                        FEATURE_PROPERTIES,
                        "feature at index " + index);
            }
            return config;
        } catch (JsonProcessingException error) {
            throw new IllegalArgumentException(
                    "Invalid feature config JSON: " + error.getOriginalMessage(), error);
        }
    }

    public static FeatureSetConfig load(Path path) {
        Objects.requireNonNull(path, "path");
        try {
            return load(Jdk8Compat.readString(path, StandardCharsets.UTF_8));
        } catch (IOException error) {
            throw new IllegalArgumentException("Failed to read feature config: " + path, error);
        }
    }

    /**
     * 业务扩展字段继续保留；与引擎核心字段高度相似的未知字段按拼写错误拒绝，
     * 避免 entity_scop/value_shap 等配置静默改变构图语义。
     */
    private static void rejectLikelyTypos(
            Map<String, Object> additionalProperties,
            Set<String> knownProperties,
            String location) {
        for (String property : additionalProperties.keySet()) {
            String suggestion = closestLikelyProperty(property, knownProperties);
            if (suggestion != null) {
                throw new IllegalArgumentException(
                        "Unknown " + location + " property '" + property
                                + "'; did you mean '" + suggestion + "'?");
            }
        }
    }

    private static String closestLikelyProperty(
            String property,
            Set<String> knownProperties) {
        if (property == null || Jdk8Compat.isBlank(property)) return null;
        String closest = null;
        int closestDistance = Integer.MAX_VALUE;
        for (String known : knownProperties) {
            int distance = editDistance(property, known);
            if (distance < closestDistance) {
                closest = known;
                closestDistance = distance;
            }
        }
        if (closest == null) return null;
        int allowedDistance = closest.length() >= 8 ? 2 : 1;
        return closestDistance <= allowedDistance ? closest : null;
    }

    private static int editDistance(String left, String right) {
        int[] previous = new int[right.length() + 1];
        int[] current = new int[right.length() + 1];
        for (int column = 0; column <= right.length(); column++) previous[column] = column;
        for (int row = 1; row <= left.length(); row++) {
            current[0] = row;
            for (int column = 1; column <= right.length(); column++) {
                int substitution = previous[column - 1]
                        + (left.charAt(row - 1) == right.charAt(column - 1) ? 0 : 1);
                current[column] = Math.min(
                        Math.min(previous[column] + 1, current[column - 1] + 1),
                        substitution);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[right.length()];
    }
}
