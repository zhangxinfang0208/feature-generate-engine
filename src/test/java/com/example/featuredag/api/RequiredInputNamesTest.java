package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.InMemoryRuntimeObserver;
import com.example.featuredag.runtime.ObservabilityOptions;
import com.example.featuredag.runtime.ObservationDetailLevel;
import com.example.featuredag.runtime.RuntimeObservabilityController;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public final class RequiredInputNamesTest {
    private static final String CONFIG = ""
            + "{\"feature_set_name\":\"input-contract\",\"version\":\"1\",\"features\":[\n"
            + "  {\"name\":\"user_score\",\"raw_name\":\"legacy_score\",\"type\":\"INT\",\n"
            + "   \"definition_type\":\"BASE\",\"entity_scopes\":[\"USER\"],\"dft\":2},\n"
            + "  {\"name\":\"item_score\",\"type\":\"INT\",\"definition_type\":\"BASE\",\n"
            + "   \"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"name\":\"unused\",\"type\":\"INT\",\"definition_type\":\"BASE\",\n"
            + "   \"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"intermediate\",\"type\":\"INT\",\"definition_type\":\"DERIVED\",\n"
            + "   \"expression\":\"add(user_score, 1)\",\"output_policy\":\"INTERNAL_ONLY\"},\n"
            + "  {\"name\":\"score\",\"type\":\"INT\",\"definition_type\":\"DERIVED\",\n"
            + "   \"expression\":\"add(intermediate, item_score)\",\"output_policy\":\"OUTPUT\"},\n"
            + "  {\"name\":\"constant\",\"type\":\"INT\",\"definition_type\":\"DERIVED\",\n"
            + "   \"expression\":\"add(1, 2)\",\"output_policy\":\"OUTPUT\"}\n"
            + "]}\n";

    @Test
    public void reportsReachableRequestKeysAndFiltersBeforeConversion() {
        FeatureDagEngine engine = engine(ExecutionEnvironment.ONLINE, "score");
        assertEquals(Jdk8Compat.setOf("user_score", "item_score"), engine.requiredInputNames());
        assertEquals(Jdk8Compat.setOf("user_score"), engine.requiredSharedInputNames());
        assertEquals(Jdk8Compat.setOf("item_score"), engine.requiredCandidateInputNames());
        Map<String, List<?>> shared = select(
                Jdk8Compat.<String, Object>mapOf("user_score", 4, "unused", new Object()),
                engine.requiredSharedInputNames());
        Map<String, List<?>> item = select(
                Jdk8Compat.<String, Object>mapOf("item_score", 5, "unused", new Object()),
                engine.requiredCandidateInputNames());
        assertEquals(Jdk8Compat.listOf(10L), engine.generate(new OnlineGenerateRequest(
                "filtered", shared, Jdk8Compat.<Map<String, List<?>>>listOf(item)))
                .candidateFeatureValues().get(0).get("score"));
        // 带默认值的源仍在依赖集合中；缺失时保留运行时默认值语义。
        assertEquals(Jdk8Compat.listOf(8L), engine.generate(new OnlineGenerateRequest(
                "default", Jdk8Compat.<String, List<?>>mapOf(), Jdk8Compat.<Map<String, List<?>>>listOf(item)))
                .candidateFeatureValues().get(0).get("score"));
        assertSame(engine.requiredInputNames(), engine.requiredInputNames());
        assertThrows(UnsupportedOperationException.class, () -> engine.requiredInputNames().clear());
        assertThrows(UnsupportedOperationException.class, () -> engine.requiredSharedInputNames().clear());
        assertThrows(UnsupportedOperationException.class, () -> engine.requiredCandidateInputNames().clear());
    }

    @Test
    public void supportsOfflineAndConstantGraphs() {
        FeatureDagEngine offline = engine(ExecutionEnvironment.OFFLINE, "score");
        assertEquals(Jdk8Compat.setOf("user_score", "item_score"), offline.requiredInputNames());
        assertEquals(Jdk8Compat.listOf(10L), offline.generate(new OfflineGenerateRequest("row",
                select(Jdk8Compat.<String, Object>mapOf("user_score", 4, "item_score", 5),
                        offline.requiredInputNames())))
                .featureValues().get("score"));
        FeatureDagEngine constant = engine(ExecutionEnvironment.ONLINE, "constant");
        assertTrue(constant.requiredInputNames().isEmpty());
        assertTrue(constant.requiredSharedInputNames().isEmpty());
        assertTrue(constant.requiredCandidateInputNames().isEmpty());
    }

    @Test
    public void diagnosticsCanBeEnabledWithoutRebuildingEngine() {
        InMemoryRuntimeObserver observer = new InMemoryRuntimeObserver(10);
        RuntimeObservabilityController controller = new RuntimeObservabilityController(
                ObservabilityOptions.builder().enabled(false).sampleRate(1.0)
                        .detailLevel(ObservationDetailLevel.NODE).build());
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, InitOptions.builder()
                .environment(ExecutionEnvironment.OFFLINE).targetFeatures(Jdk8Compat.setOf("constant"))
                .runtimeObserver(observer).observabilityController(controller).build());
        engine.generate(new OfflineGenerateRequest("disabled", Jdk8Compat.<String, List<?>>mapOf()));
        assertEquals(0, observer.receivedCount());
        controller.setEnabled(true);
        engine.generate(new OfflineGenerateRequest("enabled", Jdk8Compat.<String, List<?>>mapOf()));
        assertEquals(1, observer.receivedCount());
        assertEquals("enabled", observer.latest().executionId());
        assertFalse(observer.latest().nodes().isEmpty());
        controller.setEnabled(false);
        engine.generate(new OfflineGenerateRequest("disabled-again", Jdk8Compat.<String, List<?>>mapOf()));
        assertEquals(1, observer.receivedCount());
    }

    private static FeatureDagEngine engine(ExecutionEnvironment environment, String target) {
        return FeatureDagEngine.init(CONFIG, InitOptions.builder()
                .environment(environment).targetFeatures(Jdk8Compat.setOf(target)).build());
    }

    private static Map<String, List<?>> select(Map<String, Object> values, Set<String> names) {
        Map<String, List<?>> result = new LinkedHashMap<String, List<?>>();
        for (String name : names) {
            if (values.containsKey(name)) {
                // 不消费的值故意不可转为 Integer，确保过滤发生在转换之前。
                result.put(name, Jdk8Compat.listOf((Integer) values.get(name)));
            }
        }
        return result;
    }
}
