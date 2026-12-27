package com.example.featuredag.api;

import com.example.featuredag.definition.*;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class OnlineBorrowedInputTest {
    private static FeatureDagEngine engine(String config) {
        return FeatureDagEngine.init(config, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).planId("online-borrowed-test").build());
    }

    @Test
    public void snapshotIsolationBorrowedIdentityAndDetachedOutputs() {
        FeatureDagEngine engine = engine(OfflineBorrowedInputTest.CONFIG);
        List<Integer> sequence = new ArrayList<Integer>(Jdk8Compat.listOf(1, 2, 1));
        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        shared.put("x", sequence);
        shared.put("b", Jdk8Compat.listOf(7));
        List<Integer> target = new ArrayList<Integer>(Jdk8Compat.listOf(1));
        Map<String, List<?>> item = new LinkedHashMap<String, List<?>>();
        item.put("t", target);
        List<Map<String, List<?>>> items = new ArrayList<Map<String, List<?>>>(
                Jdk8Compat.<Map<String, List<?>>>listOf(item));
        OnlineGenerateRequest snapshot = new OnlineGenerateRequest("snapshot", shared, items);
        OnlineGenerateRequest borrowed = OnlineGenerateRequest.borrowed("borrowed", shared, items);
        assertSame(sequence, borrowed.sharedValues().get("x"));
        assertSame(target, Jdk8Compat.first(borrowed.candidates()).get("t"));
        GenerateResult actual = engine.generate(borrowed);
        GenerateResult expected = engine.generate(snapshot);
        assertEquals(expected.featureValues(), actual.featureValues());
        assertEquals(expected.candidateFeatureValues(), actual.candidateFeatureValues());
        assertEquals(Jdk8Compat.listOf(1, 1), Jdk8Compat.first(actual.candidateFeatureValues()).get("picked"));
        assertEquals(Jdk8Compat.listOf(1, 2, 1), sequence);
        assertEquals(Jdk8Compat.listOf(1), target);
        sequence.clear();
        target.clear();
        shared.clear();
        item.clear();
        items.clear();
        assertEquals(expected.featureValues(), engine.generate(snapshot).featureValues());
        assertEquals(expected.candidateFeatureValues(), engine.generate(snapshot).candidateFeatureValues());
        assertEquals(Jdk8Compat.listOf(1, 1), Jdk8Compat.first(actual.candidateFeatureValues()).get("picked"));
        assertThrows(UnsupportedOperationException.class, actual.featureValues()::clear);
        assertThrows(UnsupportedOperationException.class, actual.candidateFeatureValues()::clear);
        assertThrows(UnsupportedOperationException.class,
                Jdk8Compat.first(actual.candidateFeatureValues()).get("picked")::clear);
        assertThrows(UnsupportedOperationException.class, borrowed.sharedValues()::clear);
        assertThrows(UnsupportedOperationException.class, borrowed.candidates()::clear);
    }

    @Test
    public void candidateOrderAndConcurrentReadOnlyRequestsRemainIsolated() throws Exception {
        FeatureDagEngine engine = engine(OfflineBorrowedInputTest.CONFIG);
        Map<String, List<?>> shared = Jdk8Compat.<String, List<?>>mapOf(
                "x", Jdk8Compat.listOf(1, 2, 1), "b", Jdk8Compat.listOf(7));
        OnlineGenerateRequest first = OnlineGenerateRequest.borrowed("first", shared,
                Jdk8Compat.<Map<String, List<?>>>listOf(
                        Jdk8Compat.<String, List<?>>mapOf("t", Jdk8Compat.listOf(1)),
                        Jdk8Compat.<String, List<?>>mapOf("t", Jdk8Compat.listOf(2))));
        OnlineGenerateRequest second = OnlineGenerateRequest.borrowed("second", shared,
                Jdk8Compat.<Map<String, List<?>>>listOf(
                        Jdk8Compat.<String, List<?>>mapOf("t", Jdk8Compat.listOf(2)),
                        Jdk8Compat.<String, List<?>>mapOf("t", Jdk8Compat.listOf(1))));
        List<Map<String, List<?>>> expectedFirst = engine.generate(first).candidateFeatureValues();
        List<Map<String, List<?>>> expectedSecond = engine.generate(second).candidateFeatureValues();
        assertEquals(Jdk8Compat.listOf(1, 1), expectedFirst.get(0).get("picked"));
        assertEquals(Jdk8Compat.listOf(2), expectedFirst.get(1).get("picked"));
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Void>> calls = new ArrayList<Callable<Void>>();
            for (int i = 0; i < 16; i++) {
                boolean even = i % 2 == 0;
                calls.add(() -> {
                    assertEquals(even ? expectedFirst : expectedSecond,
                            engine.generate(even ? first : second).candidateFeatureValues());
                    return null;
                });
            }
            for (Future<Void> future : pool.invokeAll(calls)) future.get();
        } finally {
            pool.shutdown();
            try {
                if (!pool.awaitTermination(30, TimeUnit.SECONDS)) {
                    pool.shutdownNow();
                }
            } catch (InterruptedException e) {
                pool.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    public void borrowedBigintSequencesConvertExactlyAndRejectFractions() {
        FeatureDagEngine engine = engine(OfflineBorrowedInputTest.CONFIG.replace("\"type\":\"INT\"", "\"type\":\"BIGINT\""));
        for (List<?> sequence : Jdk8Compat.<List<?>>listOf(
                Jdk8Compat.listOf(1L, 2L, 1L),
                Jdk8Compat.<Object>listOf(1L, 2, 1.0))) {
            OnlineGenerateRequest request = OnlineGenerateRequest.borrowed("bigint",
                    Jdk8Compat.<String, List<?>>mapOf("x", sequence, "b", Jdk8Compat.listOf(7)),
                    Jdk8Compat.<Map<String, List<?>>>listOf(
                            Jdk8Compat.<String, List<?>>mapOf("t", Jdk8Compat.listOf(1))));
            assertEquals(Jdk8Compat.listOf(1L, 1L),
                    Jdk8Compat.first(engine.generate(request).candidateFeatureValues()).get("picked"));
        }
        OnlineGenerateRequest invalid = OnlineGenerateRequest.borrowed("invalid",
                Jdk8Compat.<String, List<?>>mapOf("x", Jdk8Compat.<Object>listOf(1L, 2.5), "b", Jdk8Compat.listOf(7)),
                Jdk8Compat.<Map<String, List<?>>>listOf(
                        Jdk8Compat.<String, List<?>>mapOf("t", Jdk8Compat.listOf(1))));
        assertThrows(FeatureGenerationException.class, () -> engine.generate(invalid));
    }

    @Test
    public void borrowedBoundaryStillValidatesNulls() {
        Map<String, List<?>> bad = new LinkedHashMap<String, List<?>>();
        bad.put("x", null);
        assertThrows(NullPointerException.class,
                () -> OnlineGenerateRequest.borrowed("id", bad, Jdk8Compat.<Map<String, List<?>>>listOf()));
        assertThrows(NullPointerException.class,
                () -> OnlineGenerateRequest.borrowed("id", Jdk8Compat.<String, List<?>>mapOf(),
                        Jdk8Compat.<Map<String, List<?>>>listOf(bad)));
        assertThrows(NullPointerException.class,
                () -> OnlineGenerateRequest.borrowed("id", Jdk8Compat.<String, List<?>>mapOf(), null));
        assertThrows(IllegalArgumentException.class,
                () -> OnlineGenerateRequest.borrowed(" ", Jdk8Compat.<String, List<?>>mapOf(),
                        Jdk8Compat.<Map<String, List<?>>>listOf()));
    }

    @Test
    public void readOnlyDecoderAvoidsCopyAndProtectsRuntimeView() {
        FeatureDefinition shared = FeatureDefinition.builder().name("shared").role(FeatureRole.RAW)
                .dataType(DataType.INT).addEntityScope(EntityScope.USER).sourceBinding("shared")
                .declaredValueShape(ValueShape.SEQUENCE).build();
        FeatureDefinition item = FeatureDefinition.builder().name("item").role(FeatureRole.RAW)
                .dataType(DataType.INT).addEntityScope(EntityScope.ITEM).sourceBinding("item")
                .declaredValueShape(ValueShape.SEQUENCE).build();
        FeatureInputDecoder decoder = FeatureInputDecoder.from(
                new LogicalDagBuilder(new ExpressionParser(), OperatorRegistry.standard())
                        .build(Jdk8Compat.listOf(shared, item), Jdk8Compat.setOf("shared", "item")));
        List<Integer> input = new ArrayList<Integer>(Jdk8Compat.listOf(1, 2));
        List<?> sharedView = (List<?>) decoder.decodeOnlineSharedReadOnly(
                Jdk8Compat.<String, List<?>>mapOf("shared", input)).get("shared");
        List<?> itemView = (List<?>) Jdk8Compat.first(decoder.decodeOnlineCandidatesReadOnly(
                Jdk8Compat.<Map<String, List<?>>>listOf(
                        Jdk8Compat.<String, List<?>>mapOf("item", input)))).get("item");
        assertThrows(UnsupportedOperationException.class, sharedView::clear);
        assertThrows(UnsupportedOperationException.class, itemView::clear);
        // 仅在解码器单测中改变底层列表，验证为视图；实际 generate 执行期间禁止修改。
        input.set(0, 9);
        assertEquals(9, Jdk8Compat.first(sharedView));
        assertEquals(9, Jdk8Compat.first(itemView));
    }
}
