package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.*;

public class OutputConstructionTest {
    private static final String CONFIG = ""
            + "{\"feature_set_name\":\"output-construction\", \"version\":\"1\", \"features\":[\n"
            + "  {\"name\":\"history\",\"raw_name\":\"history\",\"type\":\"INT\",\"definition_type\":\"BASE\",\n"
            + "   \"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"events\",\"raw_name\":\"events\",\"type\":\"EVENT_SEQUENCE\",\"definition_type\":\"BASE\",\n"
            + "   \"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"item\",\"raw_name\":\"item\",\"type\":\"INT\",\"definition_type\":\"BASE\",\n"
            + "   \"value_shape\":\"SCALAR\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"name\":\"history_out\",\"expression\":\"history\",\"type\":\"INT\",\"definition_type\":\"DERIVED\",\n"
            + "   \"value_shape\":\"SEQUENCE\",\"seq_max_length\":3,\"dft\":0},\n"
            + "  {\"name\":\"events_out\",\"expression\":\"events\",\"type\":\"EVENT_SEQUENCE\",\"definition_type\":\"DERIVED\",\n"
            + "   \"value_shape\":\"SEQUENCE\"},\n"
            + "  {\"name\":\"item_out\",\"expression\":\"item\",\"type\":\"INT\",\"definition_type\":\"DERIVED\",\n"
            + "   \"value_shape\":\"SCALAR\"}\n"
            + "]}\n";

    @Test
    public void publicConstructorKeepsDefensiveCopiesOrderAndNullElements() {
        List<Object> sharedList = new ArrayList<Object>(Arrays.<Object>asList(1, null));
        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        shared.put("first", sharedList);
        shared.put("second", Jdk8Compat.listOf(2));
        List<Object> itemList = new ArrayList<Object>(Jdk8Compat.<Object>listOf(3));
        Map<String, List<?>> item = new LinkedHashMap<String, List<?>>();
        item.put("item", itemList);
        List<Map<String, List<?>>> items = new ArrayList<Map<String, List<?>>>(
                Jdk8Compat.<Map<String, List<?>>>listOf(item));
        GenerateResult result = new GenerateResult("public", shared, items);
        sharedList.clear(); shared.clear(); itemList.clear(); item.clear(); items.clear();
        assertEquals(Jdk8Compat.listOf("first", "second"), new ArrayList<String>(result.featureValues().keySet()));
        assertEquals(Arrays.<Object>asList(1, null), result.featureValues().get("first"));
        assertEquals(Jdk8Compat.listOf(3), Jdk8Compat.first(result.candidateFeatureValues()).get("item"));
        assertFrozen(result);
        assertThrows(NullPointerException.class, () -> new GenerateResult(
                null, Jdk8Compat.<String, List<?>>mapOf(), Jdk8Compat.<Map<String, List<?>>>listOf()));
        Map<String, List<?>> invalid = new LinkedHashMap<String, List<?>>();
        invalid.put(null, Jdk8Compat.listOf(1));
        assertThrows(NullPointerException.class, () -> new GenerateResult(
                "bad", invalid, Jdk8Compat.<Map<String, List<?>>>listOf()));
    }

    @Test
    public void singletonPreservesNullAndRejectsMutation() {
        List<?> value = FeatureValueCollections.singleton(null);
        assertEquals(Collections.singletonList(null), value);
        assertThrows(UnsupportedOperationException.class, value::clear);
        assertThrows(UnsupportedOperationException.class, () -> value.set(0, null));
    }

    @Test
    public void onlineAndGroupedOutputsRemainImmutableAndIsolated() {
        FeatureDagEngine engine = engine(ExecutionEnvironment.ONLINE);
        List<Object> tags = new ArrayList<Object>(Jdk8Compat.<Object>listOf("hot"));
        Map<String, Object> nested = new LinkedHashMap<String, Object>(Jdk8Compat.<String, Object>mapOf("score", 9));
        Map<String, Object> event = new LinkedHashMap<String, Object>(
                Jdk8Compat.<String, Object>mapOf("tags", tags, "nested", nested));
        Map<String, List<?>> shared = shared(event);
        List<Map<String, List<?>>> candidates = Jdk8Compat.<Map<String, List<?>>>listOf(item(7), item(8));
        GenerateResult first = engine.generate(new OnlineGenerateRequest("first", shared, candidates));
        OnlineBatchGenerateResult grouped = engine.generateBatch(new OnlineBatchGenerateRequest("batch",
                Jdk8Compat.listOf(
                        new OnlineRequestGroup("a", shared, candidates),
                        new OnlineRequestGroup("b", shared, Jdk8Compat.<Map<String, List<?>>>listOf(item(11))))));
        assertEquals(first.featureValues(), grouped.groupResults().get(0).featureValues());
        assertEquals(first.candidateFeatureValues(), grouped.groupResults().get(0).candidateFeatureValues());
        assertEquals(Jdk8Compat.listOf(11), Jdk8Compat.first(grouped.groupResults().get(1).candidateFeatureValues()).get("item_out"));
        assertEquals(Jdk8Compat.listOf(1, 2), first.featureValues().get("history_out"));
        assertEquals(Jdk8Compat.listOf(7), Jdk8Compat.first(first.candidateFeatureValues()).get("item_out"));
        assertFrozen(first);
        grouped.groupResults().forEach(OutputConstructionTest::assertFrozen);
        tags.add("changed"); nested.put("score", 10); event.clear();
        assertEvent(first.featureValues());
        assertEvent(grouped.groupResults().get(1).featureValues());
        engine.generate(new OnlineGenerateRequest("later", shared(Jdk8Compat.<String, Object>mapOf("fresh", 1)),
                Jdk8Compat.<Map<String, List<?>>>listOf(item(99))));
        assertEquals(Jdk8Compat.listOf(7), Jdk8Compat.first(first.candidateFeatureValues()).get("item_out"));
        assertEvent(first.featureValues());
        GenerateResult empty = engine.generate(new OnlineGenerateRequest("empty",
                shared(Jdk8Compat.<String, Object>mapOf()), Jdk8Compat.<Map<String, List<?>>>listOf()));
        assertTrue(empty.candidateFeatureValues().isEmpty());
    }

    @Test
    public void offlineSingleAndBatchKeepTheSameEncodedValues() {
        FeatureDagEngine engine = engine(ExecutionEnvironment.OFFLINE);
        Map<String, List<?>> row = new LinkedHashMap<String, List<?>>(shared(Jdk8Compat.<String, Object>mapOf(
                "tags", Jdk8Compat.listOf("hot"),
                "nested", Jdk8Compat.<String, Object>mapOf("score", 9))));
        row.putAll(item(4));
        GenerateResult single = engine.generate(new OfflineGenerateRequest("offline", row));
        OfflineBatchGenerateResult batch = engine.generateBatch(new OfflineBatchGenerateRequest(
                "batch", Jdk8Compat.<Map<String, List<?>>>listOf(row, row)));
        assertEquals(single.featureValues(), batch.rows().get(0));
        assertEquals(single.featureValues(), batch.rows().get(1));
        assertFrozen(single);
        assertEvent(single.featureValues());
    }

    @Test
    public void concurrentRequestsDoNotShareMutableResultContainers() throws Exception {
        final FeatureDagEngine engine = engine(ExecutionEnvironment.ONLINE);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<GenerateResult> a = executor.submit(() -> engine.generate(new OnlineGenerateRequest(
                    "a", shared(Jdk8Compat.<String, Object>mapOf("id", 1)),
                    Jdk8Compat.<Map<String, List<?>>>listOf(item(1)))));
            Future<GenerateResult> b = executor.submit(() -> engine.generate(new OnlineGenerateRequest(
                    "b", shared(Jdk8Compat.<String, Object>mapOf("id", 2)),
                    Jdk8Compat.<Map<String, List<?>>>listOf(item(2)))));
            GenerateResult first = a.get();
            GenerateResult second = b.get();
            assertEquals(Jdk8Compat.listOf(1), Jdk8Compat.first(first.candidateFeatureValues()).get("item_out"));
            assertEquals(Jdk8Compat.listOf(2), Jdk8Compat.first(second.candidateFeatureValues()).get("item_out"));
            assertEquals(Jdk8Compat.<Map<String, Object>>listOf(Jdk8Compat.<String, Object>mapOf("id", 1)),
                    first.featureValues().get("events_out"));
            assertEquals(Jdk8Compat.<Map<String, Object>>listOf(Jdk8Compat.<String, Object>mapOf("id", 2)),
                    second.featureValues().get("events_out"));
            assertFrozen(first); assertFrozen(second);
        } finally {
            executor.shutdownNow();
        }
    }

    private static FeatureDagEngine engine(ExecutionEnvironment environment) {
        return FeatureDagEngine.init(CONFIG, InitOptions.builder().environment(environment)
                .targetFeatures(Jdk8Compat.setOf("history_out", "events_out", "item_out")).build());
    }

    private static Map<String, List<?>> shared(Map<String, Object> event) {
        return Jdk8Compat.<String, List<?>>mapOf(
                "history", Jdk8Compat.listOf(1, 2),
                "events", Jdk8Compat.<Map<String, Object>>listOf(event));
    }

    private static Map<String, List<?>> item(int value) {
        return Jdk8Compat.<String, List<?>>mapOf("item", Jdk8Compat.listOf(value));
    }

    private static void assertFrozen(GenerateResult result) {
        assertThrows(UnsupportedOperationException.class, () -> result.featureValues().put("extra", Jdk8Compat.<Object>listOf()));
        assertThrows(UnsupportedOperationException.class, () -> result.candidateFeatureValues().add(Jdk8Compat.<String, List<?>>mapOf()));
        for (List<?> values : result.featureValues().values()) {
            assertThrows(UnsupportedOperationException.class, values::clear);
        }
        for (Map<String, List<?>> row : result.candidateFeatureValues()) {
            assertThrows(UnsupportedOperationException.class, row::clear);
            row.values().forEach(values -> assertThrows(UnsupportedOperationException.class, values::clear));
        }
    }

    @SuppressWarnings("unchecked")
    private static void assertEvent(Map<String, List<?>> values) {
        Map<String, Object> event = (Map<String, Object>) Jdk8Compat.first(values.get("events_out"));
        assertEquals(Jdk8Compat.listOf("hot"), event.get("tags"));
        assertEquals(Jdk8Compat.<String, Object>mapOf("score", 9), event.get("nested"));
        assertThrows(UnsupportedOperationException.class, () -> event.put("extra", 1));
        assertThrows(UnsupportedOperationException.class, () -> ((List<Object>) event.get("tags")).add("x"));
        assertThrows(UnsupportedOperationException.class, () -> ((Map<String, Object>) event.get("nested")).put("x", 1));
    }
}
