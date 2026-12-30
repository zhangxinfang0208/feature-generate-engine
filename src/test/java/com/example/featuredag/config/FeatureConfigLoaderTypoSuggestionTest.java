package com.example.featuredag.config;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 验证 FeatureConfigLoader.closestLikelyProperty 按各属性阈值筛选并按距离与字典序确定性排序。 */
public class FeatureConfigLoaderTypoSuggestionTest {

    @Test
    public void rNameDeterministicallySuggestsRawNameAcrossLoadAndSetOrders() {
        String json =
                "{\"feature_set_name\":\"typo\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"u\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"r_name\":\"raw_u\",\"entity_scopes\":[\"USER\"]}"
                + "]}";
        try {
            FeatureConfigLoader.load(json);
            fail("Expected r_name typo to be rejected");
        } catch (IllegalArgumentException error) {
            assertTrue(error.getMessage(), error.getMessage().contains("r_name"));
            assertTrue(error.getMessage(), error.getMessage().contains("did you mean 'raw_name'"));
        }

        // 无论短属性 name（阈值 1）还是长属性 raw_name（阈值 2）先遍历，都必须稳定命中 raw_name。
        Set<String> shortFirst = new LinkedHashSet<String>(Arrays.asList("name", "raw_name"));
        Set<String> longFirst = new LinkedHashSet<String>(Arrays.asList("raw_name", "name"));
        assertEquals("raw_name", FeatureConfigLoader.closestLikelyProperty("r_name", shortFirst));
        assertEquals("raw_name", FeatureConfigLoader.closestLikelyProperty("r_name", longFirst));
    }

    @Test
    public void deterministicOrderingPrefersSmallerDistanceThenLexicographicalOrder() {
        // 相同编辑距离且都在各自阈值内时，按字典序稳定返回较小键。
        Set<String> orderA = new LinkedHashSet<String>(Arrays.asList("z_code", "a_code"));
        Set<String> orderB = new LinkedHashSet<String>(Arrays.asList("a_code", "z_code"));
        assertEquals("a_code", FeatureConfigLoader.closestLikelyProperty("x_code", orderA));
        assertEquals("a_code", FeatureConfigLoader.closestLikelyProperty("x_code", orderB));

        // 较小编辑距离优先于字典序更靠前但距离更大的候选。
        Set<String> distanceTieOrderA = new LinkedHashSet<String>(Arrays.asList("a_long_key", "z_long_key"));
        Set<String> distanceTieOrderB = new LinkedHashSet<String>(Arrays.asList("z_long_key", "a_long_key"));
        assertEquals("z_long_key", FeatureConfigLoader.closestLikelyProperty("z_long_ke", distanceTieOrderA));
        assertEquals("z_long_key", FeatureConfigLoader.closestLikelyProperty("z_long_ke", distanceTieOrderB));

        // 超出各属性阈值、空白或 null 返回 null。
        assertNull(FeatureConfigLoader.closestLikelyProperty(null, orderA));
        assertNull(FeatureConfigLoader.closestLikelyProperty("   ", orderA));
        assertNull(FeatureConfigLoader.closestLikelyProperty("unrelated_extension", orderA));
    }

    @Test
    public void legalBusinessExtensionsRemainCompatibleWhileTyposAreRejected() {
        String validJson =
                "{\"feature_set_name\":\"ext\",\"version\":\"1\",\"biz_domain\":\"ads\",\"owner_team\":\"rank\","
                + "\"features\":["
                + "{\"name\":\"u\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"entity_scopes\":[\"USER\"],"
                + "\"x_name\":\"legacy_ext\",\"biz_owner\":\"alice\",\"custom_tag\":\"v1\"},"
                + "{\"name\":\"disabled_legacy\",\"to_use\":false,\"r_name\":\"ignored_when_disabled\"}"
                + "]}";
        FeatureSetConfig loaded = FeatureConfigLoader.load(validJson);
        assertEquals("ads", loaded.additionalProperties().get("biz_domain"));
        assertEquals("rank", loaded.additionalProperties().get("owner_team"));
        assertEquals("legacy_ext", loaded.features().get(0).additionalProperties().get("x_name"));
        assertEquals("alice", loaded.features().get(0).additionalProperties().get("biz_owner"));
        assertEquals("v1", loaded.features().get(0).additionalProperties().get("custom_tag"));

        String topLevelTypo =
                "{\"feature_set_name\":\"ext\",\"versin\":\"1\",\"version\":\"1\",\"features\":[]}";
        try {
            FeatureConfigLoader.load(topLevelTypo);
            fail("Expected top-level typo to be rejected");
        } catch (IllegalArgumentException error) {
            assertTrue(error.getMessage(), error.getMessage().contains("did you mean 'version'"));
        }

        assertNull(FeatureConfigLoader.closestLikelyProperty("x_name",
                new LinkedHashSet<String>(Arrays.asList("name", "raw_name", "store_name"))));
        assertNull(FeatureConfigLoader.closestLikelyProperty("biz_owner",
                Collections.singleton("owner_id")));
    }
}
