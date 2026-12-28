package com.example.featuredag.config;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineBatchGenerateRequest;
import com.example.featuredag.api.OfflineBatchGenerateResult;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.internal.Jdk8Compat;
import org.junit.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class FeatureConfigNumericDefaultTest {
    @Test
    public void nonZeroNumericStringPreservesDefaultValue() {
        assertDefaults("INT", "\"2\"", 2);
        assertDefaults("BIGINT", "\"2\"", 2L);
        assertDefaults("DOUBLE", "\"2\"", 2.0);
        for (String type : new String[] {"INT", "BIGINT", "DOUBLE"}) {
            FeatureDagEngine engine = FeatureDagEngine.init(
                    config(type, "\"2\""), InitOptions.offline("nonzero-default"));
            Object actual = engine.generate(new OfflineGenerateRequest(
                    "missing", Collections.<String, List<?>>emptyMap()))
                    .featureValues().get("output").get(0);
            assertEquals(2.0, ((Number) actual).doubleValue(), 0.0);
        }
    }

    @Test
    public void numericStringsAndBlanksNormalizeForBaseAndDerived() {
        for (String dft : Jdk8Compat.listOf("\"0\"", "\"\"", "\"  \"", "0")) {
            assertDefaults("INT", dft, 0);
            assertDefaults("BIGINT", dft, 0L);
            assertDefaults("DOUBLE", dft, 0.0);
        }
        assertDefaults("INT", "\" -2147483648 \"", Integer.MIN_VALUE);
        assertDefaults("INT", "\"2147483647\"", Integer.MAX_VALUE);
        assertDefaults("INT", "\"1.0\"", 1);
        assertDefaults("BIGINT", "\"9223372036854775807\"", Long.MAX_VALUE);
        assertDefaults("BIGINT", "\"-9223372036854775808\"", Long.MIN_VALUE);
        assertDefaults("DOUBLE", "\" -1.25e2 \"", -125.0);
    }

    @Test
    public void invalidNumericStringsRetainFeatureAndTypeDiagnostics() {
        for (String type : Jdk8Compat.listOf("INT", "BIGINT", "DOUBLE")) {
            for (String value : Jdk8Compat.listOf("abc", "null", "NaN", "Infinity")) {
                assertInvalid(type, value);
            }
        }
        for (String value : Jdk8Compat.listOf("1.5", "2147483648", "-2147483649", "1.00000000000000000001")) {
            assertInvalid("INT", value);
        }
        for (String value : Jdk8Compat.listOf("1.5", "9223372036854775808", "-9223372036854775809")) {
            assertInvalid("BIGINT", value);
        }
        assertInvalid("DOUBLE", "1e309");
    }

    @Test
    public void nullMissingAndNonNumericTypesKeepExistingMeaning() {
        for (String type : Jdk8Compat.listOf("INT", "BIGINT", "DOUBLE")) {
            assertDefaults(type, "null", null);
            MappedFeatureSet missing = map(config(type, "null").replace(",\"dft\":null", ""));
            missing.definitions().forEach(definition -> assertNull(definition.defaultValue()));
        }
        assertDefaults("STRING", "\"\"", "");
        assertDefaults("STRING", "\"0\"", "0");
        assertDefaults("BOOLEAN", "true", true);
        assertThrows(IllegalArgumentException.class, () -> map(config("BOOLEAN", "\"\"")));
    }

    @Test
    public void publicApiUsesTypedDefaultsInSingleBatchAndSequenceFallback() {
        for (String type : Jdk8Compat.listOf("INT", "BIGINT", "DOUBLE")) {
            Object zero;
            switch (type) {
                case "INT":
                    zero = Integer.valueOf(0);
                    break;
                case "BIGINT":
                    zero = Long.valueOf(0);
                    break;
                default:
                    zero = Double.valueOf(0);
                    break;
            }
            String json = config(type, "\"\"");
            FeatureDagEngine scalar = FeatureDagEngine.init(json, InitOptions.offline("numeric-dft"));
            assertEquals(
                    Jdk8Compat.listOf(zero),
                    scalar.generate(new OfflineGenerateRequest(
                            "missing", Jdk8Compat.<String, List<?>>mapOf()))
                            .featureValues().get("output"));
            Map<String, List<?>> presentRow = Jdk8Compat.<String, List<?>>mapOf(
                    "source", Jdk8Compat.listOf(7));
            OfflineBatchGenerateResult batch = scalar.generateBatch(new OfflineBatchGenerateRequest(
                    "batch",
                    Jdk8Compat.<Map<String, List<?>>>listOf(
                            Jdk8Compat.<String, List<?>>mapOf(), presentRow)));
            assertEquals(Jdk8Compat.listOf(zero), batch.rows().get(0).get("output"));
            assertEquals(7.0, ((Number) batch.rows().get(1).get("output").get(0)).doubleValue(), 0.0);

            FeatureDagEngine sequence = FeatureDagEngine.init(
                    json.replace("SCALAR", "SEQUENCE").replace(
                            "\"expression\":\"source\"", "\"expression\":\"source\",\"seq_max_length\":3"),
                    InitOptions.offline("numeric-sequence-dft"));
            assertEquals(
                    Jdk8Compat.listOf(zero),
                    sequence.generate(new OfflineGenerateRequest(
                            "empty",
                            Jdk8Compat.<String, List<?>>mapOf("source", Jdk8Compat.<Object>listOf())))
                            .featureValues().get("output"));
        }
    }

    private static void assertDefaults(String type, String dft, Object expected) {
        map(config(type, dft)).definitions().forEach(definition ->
                assertEquals(type + " " + dft + " " + definition.name(), expected, definition.defaultValue()));
    }

    private static void assertInvalid(String type, String value) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> map(config(type, "\"" + value + "\"")));
        assertTrue(error.getMessage().contains("source"));
        assertTrue(error.getMessage().contains(type));
    }

    private static MappedFeatureSet map(String json) {
        return FeatureConfigMapper.map(
                FeatureConfigLoader.load(json),
                Jdk8Compat.<String>setOf(),
                Jdk8Compat.<String, Set<EntityScope>>mapOf());
    }

    private static String config(String type, String dft) {
        return String.format(
                "{\"feature_set_name\":\"numeric-default\",\"version\":\"1\",\"features\":[\n"
                        + "  {\"name\":\"source\",\"definition_type\":\"BASE\",\"type\":\"%s\",\n"
                        + "   \"value_shape\":\"SCALAR\",\"dft\":%s},\n"
                        + "  {\"name\":\"output\",\"definition_type\":\"DERIVED\",\"type\":\"%s\",\n"
                        + "   \"value_shape\":\"SCALAR\",\"expression\":\"source\",\"dft\":%s}\n"
                        + "]}\n",
                type, dft, type, dft);
    }
}
