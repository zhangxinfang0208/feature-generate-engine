package com.example.featuredag.config;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 覆盖公共配置中布尔值的宽松输入契约。 */
public class FlexibleBooleanDeserializerTest {

    @Test
    public void blankStringsDefaultToFalse() {
        FeatureConfig feature = loadFeature("{\n"
                + "  \"name\": \"legacy\",\n"
                + "  \"to_use\": \"\",\n"
                + "  \"is_feedback\": \"   \"\n"
                + "}\n");

        assertFalse(feature.toUse());
        assertFalse(feature.isFeedback());
    }

    @Test
    public void booleansAndBooleanStringsRetainTheirValues() {
        FeatureConfig trueFeature = loadFeature("{\n"
                + "  \"name\": \"enabled\",\n"
                + "  \"to_use\": true,\n"
                + "  \"is_feedback\": \"true\"\n"
                + "}\n");
        FeatureConfig falseFeature = loadFeature("{\n"
                + "  \"name\": \"disabled\",\n"
                + "  \"to_use\": \"false\",\n"
                + "  \"is_feedback\": false\n"
                + "}\n");

        assertTrue(trueFeature.toUse());
        assertTrue(trueFeature.isFeedback());
        assertFalse(falseFeature.toUse());
        assertFalse(falseFeature.isFeedback());
    }

    @Test
    public void missingAndNullValuesRemainUnset() {
        FeatureConfig missing = loadFeature("{\n"
                + "  \"name\": \"missing\"\n"
                + "}\n");
        FeatureConfig explicitNull = loadFeature("{\n"
                + "  \"name\": \"nulls\",\n"
                + "  \"to_use\": null,\n"
                + "  \"is_feedback\": null\n"
                + "}\n");

        assertNull(missing.toUse());
        assertNull(missing.isFeedback());
        assertNull(explicitNull.toUse());
        assertNull(explicitNull.isFeedback());
    }

    @Test
    public void nonBooleanTextStillFails() {
        assertThrows(
                IllegalArgumentException.class,
                () -> loadFeature("{\n"
                        + "  \"name\": \"invalid\",\n"
                        + "  \"to_use\": \"yes\"\n"
                        + "}\n"));
    }

    private static FeatureConfig loadFeature(String featureJson) {
        String json = String.format(
                "{\n"
                        + "  \"feature_set_name\": \"boolean-config\",\n"
                        + "  \"version\": \"1\",\n"
                        + "  \"features\": [%s]\n"
                        + "}\n",
                featureJson);
        return FeatureConfigLoader.load(json).features().get(0);
    }
}
