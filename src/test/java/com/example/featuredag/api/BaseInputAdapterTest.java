package com.example.featuredag.api;

import com.example.featuredag.config.FeatureConfigLoader;
import com.example.featuredag.config.FeatureSetConfig;
import com.example.featuredag.internal.Jdk8Compat;
import org.junit.Test;

import static org.junit.Assert.*;

public class BaseInputAdapterTest {
    private static BaseInputAdapter adapter(String config) {
        FeatureSetConfig model = FeatureConfigLoader.load("{\"features\":[{" + config + "}]}");
        return new BaseInputAdapter(Jdk8Compat.first(model.features()), "^");
    }

    @Test public void scalarSeparatorsAndRealZeroSurvive() {
        BaseInputAdapter text = adapter("\"name\":\"app\",\"type\":\"STRING\",\"dft\":\"missing\"");
        assertNull(text.normalize(null));
        assertNull(text.normalize(""));
        assertNull(text.normalize(Jdk8Compat.<Object>listOf()));
        assertNull(text.normalize(Jdk8Compat.listOf("missing")));
        assertEquals(Jdk8Compat.listOf("a^b"), text.normalize("a^b"));
        assertEquals(Jdk8Compat.listOf(0), adapter("\"name\":\"n\",\"type\":\"INT\",\"dft\":0").normalize(0L));
    }

    @Test public void doubleConversionUsesCanonicalFloatTextForScalarsAndSequences() {
        BaseInputAdapter time = adapter("\"name\":\"time\",\"type\":\"DOUBLE\"");
        assertEquals(Jdk8Compat.listOf(1795884500.0d), time.normalize(1.795884584E9f));
        assertEquals(Jdk8Compat.listOf(1795884584.0d), time.normalize(1795884584L));
        BaseInputAdapter times = adapter("\"name\":\"times\",\"type\":\"DOUBLE\",\"value_shape\":\"SEQUENCE\"");
        assertEquals(Jdk8Compat.listOf(1795884500.0d, 0.0d), times.normalize(new float[]{1.795884584E9f, 0f}));
    }

    @Test public void numericMissingMarkerMatchesCanonicalTextAndExactInteger() {
        String id = "\"name\":\"id\",\"type\":\"BIGINT\",\"missing_value\":";
        BaseInputAdapter numeric = adapter(id + "1.2345678901234568E18");
        assertNull(numeric.normalize(1.2345678901234568E18d));
        assertNull(numeric.normalize(1234567890123456800L));
        assertEquals(Jdk8Compat.listOf(1234567890123456801L), numeric.normalize(1234567890123456801L));
        assertNull(adapter(id + "\"1234567890123456800\"").normalize(1234567890123456800L));
    }

    @Test public void explicitNullDisablesImplicitMissingMarker() {
        BaseInputAdapter text = adapter("\"name\":\"app\",\"type\":\"STRING\",\"dft\":\"missing\",\"missing_value\":null");
        assertEquals(Jdk8Compat.listOf("missing"), text.normalize("missing"));
        assertEquals(Jdk8Compat.listOf("null"), text.normalize("null"));
    }

    @Test public void sequenceDistinguishesNoDataFromZeroEvents() {
        BaseInputAdapter seq = adapter("\"name\":\"seq\",\"type\":\"STRING\",\"seq_max_length\":365,\"missing_value\":\"UNKNOWN\"");
        assertNull(seq.normalize("UNKNOWN"));
        assertNull(seq.normalize(new String[]{"UNKNOWN"}));
        assertEquals(Jdk8Compat.<Object>listOf(), seq.normalize(new String[0]));
        assertEquals(Jdk8Compat.listOf("A", "", "UNKNOWN"), seq.normalize("A^^UNKNOWN"));
        BaseInputAdapter numeric = adapter("\"name\":\"seq\",\"type\":\"BIGINT\",\"value_shape\":\"VECTOR\",\"missing_value\":-1");
        assertNull(numeric.normalize(new long[]{-1}));
        assertNull(numeric.normalize(Jdk8Compat.listOf("-1.00")));
        assertEquals(Jdk8Compat.listOf(0L, -1L), numeric.normalize(new long[]{0, -1}));
    }

    @Test public void invalidNumericTokensNeverShiftIndicesOrTurnIntoDefaults() {
        String numeric = "\"name\":\"seq\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"list_separator\":\"|\"";
        BaseInputAdapter strict = adapter(numeric);
        assertEquals(Jdk8Compat.listOf(1, 2), strict.normalize("1|2"));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> strict.normalize("1|bad|3"));
        assertTrue(error.getMessage().contains("index 1"));
        assertNull(adapter(numeric + ",\"invalid_input_as_missing\":true").normalize("1|bad|3"));
    }
}
