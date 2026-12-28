package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class PositionOutputReuseTest {
    private static FeatureDagEngine engine() {
        return FeatureDagEngine.init(""
                + "{\"feature_set_name\":\"positions\",\"version\":\"1\",\"features\":[\n"
                + "  {\"name\":\"s\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
                + "  {\"name\":\"k\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},\n"
                + "  {\"name\":\"all\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\n"
                + "   \"expression\":\"find_indices(s,k)\",\"seq_max_length\":10},\n"
                + "  {\"name\":\"prefix\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\n"
                + "   \"expression\":\"find_indices(s,k)\",\"seq_max_length\":2}\n"
                + "]}\n", InitOptions.online("positions"));
    }

    @Test
    public void repeatedPositionsCanBeSharedWithoutSharingTheTruncationPolicy() {
        List<Map<String, List<?>>> candidates = Jdk8Compat.<Map<String, List<?>>>listOf(
                Jdk8Compat.<String, List<?>>mapOf("k", Jdk8Compat.listOf("b")),
                Jdk8Compat.<String, List<?>>mapOf("k", Jdk8Compat.listOf("a")),
                Jdk8Compat.<String, List<?>>mapOf("k", Jdk8Compat.listOf("b")),
                Jdk8Compat.<String, List<?>>mapOf("k", Jdk8Compat.listOf("a")));
        FeatureDagEngine engine = engine();
        OnlineGenerateRequest request = new OnlineGenerateRequest("r",
                Jdk8Compat.<String, List<?>>mapOf("s", Jdk8Compat.listOf("a", "a", "b", "a")), candidates);
        List<Map<String, List<?>>> rows = engine.generate(request).candidateFeatureValues();
        assertEquals(Jdk8Compat.listOf(0, 1, 3), rows.get(1).get("all"));
        assertEquals(Jdk8Compat.listOf(0, 1), rows.get(3).get("prefix"));
        assertSame(rows.get(1).get("all"), rows.get(3).get("all"));
        assertThrows(UnsupportedOperationException.class, rows.get(3).get("all")::clear);
        List<Map<String, List<?>>> other = engine.generate(new OnlineGenerateRequest("r2",
                Jdk8Compat.<String, List<?>>mapOf("s", Jdk8Compat.listOf("b", "a")), candidates)).candidateFeatureValues();
        assertEquals(Jdk8Compat.listOf(1), other.get(1).get("all"));
        assertEquals(Jdk8Compat.listOf(0, 1, 3), rows.get(3).get("all"));
    }
}
