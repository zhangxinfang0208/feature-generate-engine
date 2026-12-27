package com.example.featuredag.config;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.internal.Jdk8Compat;

import org.junit.Test;

import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

/** 覆盖显式 DAG 定义与历史宽松特征条目的校验边界。 */
public class FeatureConfigExplicitDefinitionValidationTest {

    @Test
    public void implicitLegacyEntriesAllowMissingKeyFields() {
        MappedFeatureSet mapped = map("{\n"
                + "  \"feature_set_name\": \"explicit-definition-validation\",\n"
                + "  \"version\": \"1\",\n"
                + "  \"features\": [\n"
                + "    {\n"
                + "      \"catalog\": \"/unused/anonymous\"\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"legacy_unused\",\n"
                + "      \"raw_name\": \"\",\n"
                + "      \"type\": \"\",\n"
                + "      \"definition_type\": \" \"\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"source\",\n"
                + "      \"raw_name\": \"\",\n"
                + "      \"type\": \"STRING\",\n"
                + "      \"definition_type\": \"BASE\",\n"
                + "      \"entity_scopes\": [\"USER\"]\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"output\",\n"
                + "      \"type\": \"STRING\",\n"
                + "      \"definition_type\": \"DERIVED\",\n"
                + "      \"expression\": \"source\",\n"
                + "      \"output_policy\": \"OUTPUT\",\n"
                + "      \"entity_scopes\": [\"USER\"]\n"
                + "    }\n"
                + "  ]\n"
                + "}\n");

        assertEquals(3, mapped.definitions().size());
        FeatureDefinition legacy = definition(mapped, "legacy_unused");
        assertEquals(DataType.UNKNOWN, legacy.dataType());
        assertEquals("legacy_unused", legacy.sourceBinding());
        assertEquals("source", definition(mapped, "source").sourceBinding());
    }

    @Test
    public void explicitBaseStillRequiresType() {
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> map("{\n"
                        + "  \"feature_set_name\": \"explicit-base-validation\",\n"
                        + "  \"version\": \"1\",\n"
                        + "  \"features\": [\n"
                        + "    {\n"
                        + "      \"name\": \"source\",\n"
                        + "      \"raw_name\": \"\",\n"
                        + "      \"definition_type\": \"BASE\",\n"
                        + "      \"entity_scopes\": [\"USER\"]\n"
                        + "    },\n"
                        + "    {\n"
                        + "      \"name\": \"output\",\n"
                        + "      \"type\": \"STRING\",\n"
                        + "      \"definition_type\": \"DERIVED\",\n"
                        + "      \"expression\": \"source\",\n"
                        + "      \"output_policy\": \"OUTPUT\"\n"
                        + "    }\n"
                        + "  ]\n"
                        + "}\n"));

        assertEquals("type for feature source must not be blank", error.getMessage());
    }

    @Test
    public void explicitDerivedStillRequiresTypeAndExpression() {
        IllegalArgumentException missingType = assertThrows(
                IllegalArgumentException.class,
                () -> map(configWithDerived("{\n"
                        + "  \"name\": \"output\",\n"
                        + "  \"definition_type\": \"DERIVED\",\n"
                        + "  \"expression\": \"source\",\n"
                        + "  \"output_policy\": \"OUTPUT\"\n"
                        + "}\n")));
        assertEquals("type for feature output must not be blank", missingType.getMessage());

        IllegalArgumentException missingExpression = assertThrows(
                IllegalArgumentException.class,
                () -> map(configWithDerived("{\n"
                        + "  \"name\": \"output\",\n"
                        + "  \"type\": \"STRING\",\n"
                        + "  \"definition_type\": \"DERIVED\",\n"
                        + "  \"output_policy\": \"OUTPUT\"\n"
                        + "}\n")));
        assertEquals(
                "expression for DERIVED feature output must not be blank",
                missingExpression.getMessage());
    }

    @Test
    public void disabledEntriesAreFilteredBeforeDagFieldValidation() {
        MappedFeatureSet mapped = map("{\n"
                + "  \"feature_set_name\": \"disabled-entry-filter\",\n"
                + "  \"version\": \"1\",\n"
                + "  \"features\": [\n"
                + "    {\n"
                + "      \"name\": \"disabled_invalid\",\n"
                + "      \"to_use\": false,\n"
                + "      \"definition_type\": \"DERIVED\",\n"
                + "      \"type\": \"\",\n"
                + "      \"expression\": \"\",\n"
                + "      \"output_policy\": \"NOT_VALID\",\n"
                + "      \"value_shap\": \"NOT_VALID\",\n"
                + "      \"seq_max_length\": 0,\n"
                + "      \"entity_scopes\": [null]\n"
                + "    },\n"
                + "    {\n"
                + "      \"to_use\": \"\",\n"
                + "      \"definition_type\": \"NOT_VALID\"\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"source\",\n"
                + "      \"type\": \"STRING\",\n"
                + "      \"definition_type\": \"BASE\",\n"
                + "      \"entity_scopes\": [\"USER\"]\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"output\",\n"
                + "      \"type\": \"STRING\",\n"
                + "      \"definition_type\": \"DERIVED\",\n"
                + "      \"expression\": \"source\",\n"
                + "      \"output_policy\": \"OUTPUT\",\n"
                + "      \"entity_scopes\": [\"USER\"]\n"
                + "    }\n"
                + "  ]\n"
                + "}\n");

        assertEquals(2, mapped.definitions().size());
        assertFalse(mapped.definitions().stream()
                .anyMatch(definition -> definition.name().equals("disabled_invalid")));
    }

    @Test
    public void enabledDerivedStillRejectsDisabledDependency() {
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> map("{\n"
                        + "  \"feature_set_name\": \"disabled-dependency\",\n"
                        + "  \"version\": \"1\",\n"
                        + "  \"features\": [\n"
                        + "    {\n"
                        + "      \"name\": \"disabled_source\",\n"
                        + "      \"to_use\": false,\n"
                        + "      \"definition_type\": \"BASE\"\n"
                        + "    },\n"
                        + "    {\n"
                        + "      \"name\": \"output\",\n"
                        + "      \"type\": \"STRING\",\n"
                        + "      \"definition_type\": \"DERIVED\",\n"
                        + "      \"expression\": \"disabled_source\",\n"
                        + "      \"output_policy\": \"OUTPUT\"\n"
                        + "    }\n"
                        + "  ]\n"
                        + "}\n"));

        assertEquals(
                "Referenced feature is disabled: disabled_source (from output)",
                error.getMessage());
    }

    @Test
    public void requestedDisabledTargetKeepsDisabledDiagnostic() {
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> map("{\n"
                        + "  \"feature_set_name\": \"disabled-target\",\n"
                        + "  \"version\": \"1\",\n"
                        + "  \"features\": [\n"
                        + "    {\n"
                        + "      \"name\": \"disabled_output\",\n"
                        + "      \"to_use\": false,\n"
                        + "      \"definition_type\": \"DERIVED\"\n"
                        + "    },\n"
                        + "    {\n"
                        + "      \"name\": \"source\",\n"
                        + "      \"type\": \"STRING\",\n"
                        + "      \"definition_type\": \"BASE\",\n"
                        + "      \"entity_scopes\": [\"USER\"]\n"
                        + "    },\n"
                        + "    {\n"
                        + "      \"name\": \"output\",\n"
                        + "      \"type\": \"STRING\",\n"
                        + "      \"definition_type\": \"DERIVED\",\n"
                        + "      \"expression\": \"source\",\n"
                        + "      \"output_policy\": \"OUTPUT\",\n"
                        + "      \"entity_scopes\": [\"USER\"]\n"
                        + "    }\n"
                        + "  ]\n"
                        + "}\n", Jdk8Compat.setOf("disabled_output")));

        assertEquals("Target feature is disabled: disabled_output", error.getMessage());
    }

    private static String configWithDerived(String derived) {
        return String.format(
                "{\n"
                        + "  \"feature_set_name\": \"explicit-derived-validation\",\n"
                        + "  \"version\": \"1\",\n"
                        + "  \"features\": [\n"
                        + "    {\n"
                        + "      \"name\": \"source\",\n"
                        + "      \"raw_name\": \"source\",\n"
                        + "      \"type\": \"STRING\",\n"
                        + "      \"definition_type\": \"BASE\",\n"
                        + "      \"entity_scopes\": [\"USER\"]\n"
                        + "    },\n"
                        + "    %s\n"
                        + "  ]\n"
                        + "}\n",
                derived);
    }

    private static MappedFeatureSet map(String json) {
        return map(json, Jdk8Compat.<String>setOf());
    }

    private static MappedFeatureSet map(String json, Set<String> targets) {
        return FeatureConfigMapper.map(
                FeatureConfigLoader.load(json),
                targets,
                Jdk8Compat.<String, Set<EntityScope>>mapOf());
    }

    private static FeatureDefinition definition(MappedFeatureSet mapped, String name) {
        return mapped.definitions().stream()
                .filter(definition -> definition.name().equals(name))
                .findFirst()
                .get();
    }
}
