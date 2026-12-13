package com.example.featuredag.api;

import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class PositionOutputReuseTest {
    private static FeatureDagEngine engine() {
        return FeatureDagEngine.init("""
                {"feature_set_name":"positions","version":"1","features":[
                  {"name":"s","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
                  {"name":"k","definition_type":"BASE","type":"STRING","entity_scopes":["ITEM"]},
                  {"name":"all","definition_type":"DERIVED","type":"INT","value_shape":"SEQUENCE",
                   "expression":"find_indices(s,k)","seq_max_length":10},
                  {"name":"prefix","definition_type":"DERIVED","type":"INT","value_shape":"SEQUENCE",
                   "expression":"find_indices(s,k)","seq_max_length":2}
                ]}
                """, InitOptions.online("positions"));
    }

    @Test
    public void repeatedPositionsCanBeSharedWithoutSharingTheTruncationPolicy() {
        List<Map<String, List<?>>> candidates = List.of(Map.of("k", List.of("b")), Map.of("k", List.of("a")),
                Map.of("k", List.of("b")), Map.of("k", List.of("a")));
        var engine = engine();
        var request = new OnlineGenerateRequest("r", Map.of("s", List.of("a", "a", "b", "a")), candidates);
        var rows = engine.generate(request).candidateFeatureValues();
        assertEquals(List.of(0, 1, 3), rows.get(1).get("all"));
        assertEquals(List.of(0, 1), rows.get(3).get("prefix"));
        assertSame(rows.get(1).get("all"), rows.get(3).get("all"));
        assertThrows(UnsupportedOperationException.class, rows.get(3).get("all")::clear);
        var other = engine.generate(new OnlineGenerateRequest("r2",
                Map.of("s", List.of("b", "a")), candidates)).candidateFeatureValues();
        assertEquals(List.of(1), other.get(1).get("all"));
        assertEquals(List.of(0, 1, 3), rows.get(3).get("all"));
    }
}
