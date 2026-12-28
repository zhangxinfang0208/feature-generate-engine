package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.performance.LargeOnlineWorkload;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class OnlineColumnarOutputTest {
    @Test public void largeWorkloadMatchesRowsAndFreezesResults() throws Exception {
        LargeOnlineWorkload workload = new LargeOnlineWorkload(512, 300, 8);
        FeatureDagEngine engine = workload.engine(false);
        for (int r = 0; r < 8; r++) {
            OnlineGenerateRequest raw = workload.request(r);
            List<String> ids = new ArrayList<String>();
            for (int i = 0; i < 300; i++) ids.add("item_" + i);
            Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>();
            for (String name : engine.requiredCandidateInputNames()) {
                List<Object> values = new ArrayList<Object>();
                for (Map<String, List<?>> row : raw.candidates()) values.add(Jdk8Compat.first(row.get(name)));
                columns.put(name, values);
            }
            OnlineColumnarGenerateResult result = engine.generateColumnarResult(OnlineColumnarGenerateRequest.borrowed(
                    "test", raw.sharedValues(), ids, columns));
            GenerateResult rows = engine.generate(raw);
            assertEquals(rows.featureValues(), result.sharedFeatureValues());
            assertEquals(ids, result.candidateIds());
            for (int i = 0; i < 300; i++) {
                assertEquals(rows.candidateFeatureValues().get(i).keySet(), result.candidateFeatureColumns().keySet());
                for (Map.Entry<String, List<?>> e : result.candidateFeatureColumns().entrySet()) {
                    Object cell = e.getValue().get(i);
                    assertEquals(rows.candidateFeatureValues().get(i).get(e.getKey()),
                            cell instanceof List<?> ? cell : Collections.singletonList(cell));
                }
            }
            ids.set(0, "changed");
            assertEquals("item_0", Jdk8Compat.first(result.candidateIds()));
            assertThrows(UnsupportedOperationException.class, () -> result.candidateFeatureColumns().clear());
            assertThrows(UnsupportedOperationException.class, () -> result.candidateFeatureColumns().values().iterator().next().clear());
        }
    }

    @Test public void sequenceTruncationAndShortLengthsStoreNamesAndEmptyCandidates() {
        String config = ""
            + "{\"feature_set_name\":\"output\",\"version\":\"1\",\"features\":[\n"
            + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "{\"name\":\"y\",\"store_name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"x\",\"seq_max_length\":3,\"dft\":-1}]}\n";
        FeatureDagEngine engine = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE).build());
        OnlineColumnarGenerateResult result = engine.generateColumnarResult(OnlineColumnarGenerateRequest.borrowed(
                "test",
                Jdk8Compat.<String, List<?>>mapOf(),
                Jdk8Compat.listOf("a", "b"),
                Jdk8Compat.<String, List<?>>mapOf("x", Jdk8Compat.<List<Integer>>listOf(
                        Jdk8Compat.listOf(1), Jdk8Compat.listOf(2, 3, 4, 5)))));
        assertEquals(Jdk8Compat.<List<Integer>>listOf(Jdk8Compat.listOf(1), Jdk8Compat.listOf(2, 3, 4)),
                result.candidateFeatureColumns().get("out"));
        assertThrows(UnsupportedOperationException.class, () -> ((List<?>) result.candidateFeatureColumns().get("out").get(0)).clear());
        OnlineColumnarGenerateResult empty = engine.generateColumnarResult(OnlineColumnarGenerateRequest.borrowed(
                "empty",
                Jdk8Compat.<String, List<?>>mapOf(),
                Jdk8Compat.<String>listOf(),
                Jdk8Compat.<String, List<?>>mapOf()));
        assertTrue(empty.candidateIds().isEmpty());
        assertEquals(Jdk8Compat.<Object>listOf(), empty.candidateFeatureColumns().get("out"));
    }
}
