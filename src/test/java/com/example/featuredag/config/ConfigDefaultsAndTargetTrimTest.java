package com.example.featuredag.config;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.FeatureDagInitializationException;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 覆盖配置数值 dft 精确解析（含非 dft 属性兼容）与 targetFeatures 统一 trim 语义。 */
public class ConfigDefaultsAndTargetTrimTest {
    @Test
    public void numericDefaultValuesPreserveExactBigintPrecisionAndRejectInexactOrNonFiniteNumbers() {
        String validJson = "{\"feature_set_name\":\"exact-dft\",\"version\":\"1\",\"top_rate\":2.25,\"features\":["
                + "{\"name\":\"b_big\",\"definition_type\":\"BASE\",\"type\":\"BIGINT\",\"entity_scopes\":[\"USER\"],"
                + "\"dft\":9007199254740993.0,\"custom_weight\":1.5},"
                + "{\"name\":\"b_max\",\"definition_type\":\"BASE\",\"type\":\"BIGINT\",\"entity_scopes\":[\"USER\"],"
                + "\"dft\":9223372036854775807.0},"
                + "{\"name\":\"b_min\",\"definition_type\":\"BASE\",\"type\":\"BIGINT\",\"entity_scopes\":[\"USER\"],"
                + "\"dft\":-9223372036854775808.0},"
                + "{\"name\":\"b_str\",\"definition_type\":\"BASE\",\"type\":\"BIGINT\",\"entity_scopes\":[\"USER\"],"
                + "\"dft\":\" 9007199254740993.0 \"},"
                + "{\"name\":\"b_blank\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"entity_scopes\":[\"USER\"],"
                + "\"dft\":\"   \"},"
                + "{\"name\":\"b_int_max\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"entity_scopes\":[\"USER\"],"
                + "\"dft\":2147483647.0},"
                + "{\"name\":\"b_dbl\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"entity_scopes\":[\"USER\"],"
                + "\"dft\":1.5},"
                + "{\"name\":\"b_obj\",\"definition_type\":\"BASE\",\"type\":\"OBJECT\",\"entity_scopes\":[\"USER\"],"
                + "\"dft\":{\"weight\":1.5,\"count\":2}},"
                + "{\"name\":\"disabled_huge\",\"definition_type\":\"BASE\",\"type\":\"DOUBLE\",\"to_use\":false,\"dft\":1e309},"
                + "{\"name\":\"empty_seq\",\"definition_type\":\"BASE\",\"type\":\"BIGINT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"d_out\",\"definition_type\":\"DERIVED\",\"type\":\"BIGINT\","
                + "\"expression\":\"b_big\",\"dft\":9007199254740993.0},"
                + "{\"name\":\"d_fallback\",\"definition_type\":\"DERIVED\",\"type\":\"BIGINT\","
                + "\"expression\":\"first_element(empty_seq)\",\"dft\":9007199254740993.0}"
                + "]}";

        FeatureSetConfig loaded = FeatureConfigLoader.load(validJson);
        // 非 dft 属性继续沿用 Double 反序列化，不受 dft 精确解析器影响
        Object topRate = loaded.additionalProperties().get("top_rate");
        assertTrue(topRate instanceof Double);
        assertEquals(Double.valueOf(2.25), topRate);
        Object customWeight = loaded.features().get(0).additionalProperties().get("custom_weight");
        assertTrue(customWeight instanceof Double);
        assertEquals(Double.valueOf(1.5), customWeight);

        MappedFeatureSet mapped = FeatureConfigMapper.map(
                loaded, Collections.<String>emptySet(), Collections.<String, Set<EntityScope>>emptyMap());
        assertEquals(Long.valueOf(9007199254740993L), definitionByName(mapped, "b_big").defaultValue());
        assertEquals(Long.valueOf(Long.MAX_VALUE), definitionByName(mapped, "b_max").defaultValue());
        assertEquals(Long.valueOf(Long.MIN_VALUE), definitionByName(mapped, "b_min").defaultValue());
        assertEquals(Long.valueOf(9007199254740993L), definitionByName(mapped, "b_str").defaultValue());
        assertEquals(Integer.valueOf(0), definitionByName(mapped, "b_blank").defaultValue());
        assertEquals(Integer.valueOf(Integer.MAX_VALUE), definitionByName(mapped, "b_int_max").defaultValue());
        assertEquals(Double.valueOf(1.5), definitionByName(mapped, "b_dbl").defaultValue());
        assertEquals(Long.valueOf(9007199254740993L), definitionByName(mapped, "d_out").defaultValue());
        @SuppressWarnings("unchecked")
        Map<String, Object> objDft = (Map<String, Object>) definitionByName(mapped, "b_obj").defaultValue();
        assertTrue(objDft.get("weight") instanceof Double);
        assertEquals(Double.valueOf(1.5), objDft.get("weight"));

        // 端到端验证 BASE 缺失回填与 DERIVED 失败回填均得到无损 9007199254740993L
        FeatureDagEngine engine = FeatureDagEngine.init(validJson, InitOptions.offline("exact-dft"));
        GenerateResult result = engine.generate(new OfflineGenerateRequest(
                "r1",
                Collections.<String, List<?>>singletonMap("empty_seq", Collections.emptyList())));
        assertEquals(Collections.<Object>singletonList(Long.valueOf(9007199254740993L)),
                result.featureValues().get("d_out"));
        assertEquals(Collections.<Object>singletonList(Long.valueOf(9007199254740993L)),
                result.featureValues().get("d_fallback"));
    }

    @Test
    public void rejectsInexactIntAndNonFiniteDoubleDefaultsForBothJsonNumbersAndStrings() {
        assertDefaultRejected("INT", "1.00000000000000001");
        assertDefaultRejected("INT", "\"1.00000000000000001\"");
        assertDefaultRejected("INT", "2147483648.0");
        assertDefaultRejected("INT", "1e100000");
        assertDefaultRejected("BIGINT", "1.00000000000000001");
        assertDefaultRejected("BIGINT", "9223372036854775808.0");
        assertDefaultRejected("BIGINT", "1e100000");
        assertDefaultRejected("DOUBLE", "1e309");
        assertDefaultRejected("DOUBLE", "-1e309");
        assertDefaultRejected("DOUBLE", "\"1e309\"");
        assertDefaultRejected("DOUBLE", "\"-1e309\"");
    }

    @Test
    public void targetFeaturesTrimsConsistentlyDuringValidationAndReturnWithoutDroppingTargets() {
        String configJson = "{\"feature_set_name\":\"trim-targets\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"disabled_f\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(x,9)\",\"to_use\":false},"
                + "{\"name\":\"internal_f\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(x,3)\",\"output_policy\":\"INTERNAL_ONLY\"},"
                + "{\"name\":\"a\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(x,1)\"},"
                + "{\"name\":\"b\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(x,2)\"}"
                + "]}";
        FeatureSetConfig loaded = FeatureConfigLoader.load(configJson);

        // 单独传入带空白的 " b "
        MappedFeatureSet onlyB = FeatureConfigMapper.map(
                loaded,
                Collections.singleton(" b "),
                Collections.<String, Set<EntityScope>>emptyMap());
        assertEquals(Collections.singleton("b"), onlyB.targetFeatures());
        assertEquals(1, onlyB.outputs().size());
        assertEquals("b", onlyB.outputs().get(0).featureName());

        // "a" 与 " b " 共存不丢 b，且重复项 ("b", " b ") 自动去重
        Set<String> mixed = new LinkedHashSet<String>(Arrays.asList("a", " b "));
        MappedFeatureSet both = FeatureConfigMapper.map(
                loaded, mixed, Collections.<String, Set<EntityScope>>emptyMap());
        assertEquals(new LinkedHashSet<String>(Arrays.asList("a", "b")), both.targetFeatures());
        assertEquals(2, both.outputs().size());

        Set<String> duplicated = new LinkedHashSet<String>(Arrays.asList("b", " b "));
        MappedFeatureSet deduped = FeatureConfigMapper.map(
                loaded, duplicated, Collections.<String, Set<EntityScope>>emptyMap());
        assertEquals(Collections.singleton("b"), deduped.targetFeatures());

        // 公共 InitOptions + FeatureDagEngine 入口同样保留 a 和 b
        InitOptions options = InitOptions.builder()
                .environment(ExecutionEnvironment.OFFLINE)
                .targetFeatures(mixed)
                .build();
        assertEquals(new LinkedHashSet<String>(Arrays.asList("a", "b")), options.targetFeatures());
        FeatureDagEngine engine = FeatureDagEngine.init(configJson, options);
        GenerateResult result = engine.generate(new OfflineGenerateRequest(
                "r1", Collections.<String, List<?>>singletonMap("x", Collections.<Object>singletonList(10))));
        assertEquals(Collections.<Object>singletonList(Long.valueOf(11L)), result.featureValues().get("a"));
        assertEquals(Collections.<Object>singletonList(Long.valueOf(12L)), result.featureValues().get("b"));

        // 关键反例：空白、禁用、BASE、INTERNAL_ONLY 均按规范名拒绝
        assertThrows(FeatureDagInitializationException.class, new ThrowingRunnable() {
            @Override
            public void run() {
                FeatureDagEngine.init(configJson, InitOptions.builder()
                        .environment(ExecutionEnvironment.OFFLINE)
                        .targetFeatures(Collections.singleton("   "))
                        .build());
            }
        });
        assertTargetInvalid(loaded, " disabled_f ", "disabled");
        assertTargetInvalid(loaded, " x ", "must be derived");
        assertTargetInvalid(loaded, " internal_f ", "INTERNAL_ONLY");
    }

    private static void assertDefaultRejected(final String type, final String rawDftJson) {
        final String json = "{\"feature_set_name\":\"bad-dft\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"" + type
                + "\",\"entity_scopes\":[\"USER\"],\"dft\":" + rawDftJson + "},"
                + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"" + type
                + "\",\"expression\":\"x\"}"
                + "]}";
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, new ThrowingRunnable() {
            @Override
            public void run() {
                FeatureConfigMapper.map(
                        FeatureConfigLoader.load(json),
                        Collections.<String>emptySet(),
                        Collections.<String, Set<EntityScope>>emptyMap());
            }
        });
        assertTrue(error.getMessage(), error.getMessage().contains(type));
    }

    private static void assertTargetInvalid(
            final FeatureSetConfig config, final String requestedTarget, String expectedFragment) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, new ThrowingRunnable() {
            @Override
            public void run() {
                FeatureConfigMapper.map(
                        config,
                        Collections.singleton(requestedTarget),
                        Collections.<String, Set<EntityScope>>emptyMap());
            }
        });
        assertTrue(error.getMessage(), error.getMessage().contains(expectedFragment));
    }

    private static FeatureDefinition definitionByName(MappedFeatureSet mapped, String name) {
        for (FeatureDefinition definition : mapped.definitions()) {
            if (name.equals(definition.name())) return definition;
        }
        throw new AssertionError("Missing feature definition: " + name);
    }
}
