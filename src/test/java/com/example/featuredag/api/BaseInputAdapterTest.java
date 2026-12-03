package com.example.featuredag.api;

import com.example.featuredag.config.FeatureConfigLoader;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class BaseInputAdapterTest {
    private static BaseInputAdapter adapter(String config) {
        var model = FeatureConfigLoader.load("{\"features\":[{" + config + "}]}");
        return new BaseInputAdapter(model.features().getFirst(), "^");
    }

    @Test public void scalarSeparatorsAndRealZeroSurvive() {
        var text = adapter("\"name\":\"app\",\"type\":\"STRING\",\"dft\":\"missing\"");
        assertNull(text.normalize(null));
        assertNull(text.normalize(""));
        assertNull(text.normalize(List.of()));
        assertNull(text.normalize(List.of("missing")));
        assertEquals(List.of("a^b"), text.normalize("a^b"));
        assertEquals(List.of(0), adapter("\"name\":\"n\",\"type\":\"INT\",\"dft\":0").normalize(0L));
    }

    @Test public void sequenceDistinguishesNoDataFromZeroEvents() {
        var seq = adapter("\"name\":\"seq\",\"type\":\"STRING\",\"seq_max_length\":365,\"missing_value\":\"UNKNOWN\"");
        assertNull(seq.normalize("UNKNOWN"));
        assertNull(seq.normalize(new String[]{"UNKNOWN"}));
        assertEquals(List.of(), seq.normalize(new String[0]));
        assertEquals(List.of("A", "", "UNKNOWN"), seq.normalize("A^^UNKNOWN"));
        var numeric = adapter("\"name\":\"seq\",\"type\":\"BIGINT\",\"value_shape\":\"VECTOR\",\"missing_value\":-1");
        assertNull(numeric.normalize(new long[]{-1}));
        assertNull(numeric.normalize(List.of("-1.00")));
        assertEquals(List.of(0L, -1L), numeric.normalize(new long[]{0, -1}));
    }

    @Test public void invalidNumericTokensNeverShiftIndicesOrTurnIntoDefaults() {
        String numeric = "\"name\":\"seq\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"list_separator\":\"|\"";
        var strict = adapter(numeric);
        assertEquals(List.of(1, 2), strict.normalize("1|2"));
        var error = assertThrows(IllegalArgumentException.class, () -> strict.normalize("1|bad|3"));
        assertTrue(error.getMessage().contains("index 1"));
        assertNull(adapter(numeric + ",\"invalid_input_as_missing\":true").normalize("1|bad|3"));
    }
}
