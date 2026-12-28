package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.physical.PhysicalPlan;
import com.example.featuredag.runtime.ExecutionResult;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class OfflineBorrowedInputTest {
    public static final String CONFIG = "{\"feature_set_name\":\"offline-borrowed-test\",\"version\":\"1\",\"features\":[\n"
            + "  {\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"t\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SCALAR\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"name\":\"b\",\"definition_type\":\"BASE\",\"type\":\"BIGINT\",\"value_shape\":\"SCALAR\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"picked\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"slice_by_indices(x, find_indices(x, t))\",\"output_policy\":\"OUTPUT\"},\n"
            + "  {\"name\":\"count\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SCALAR\",\"expression\":\"count_distinct(x)\",\"output_policy\":\"OUTPUT\"},\n"
            + "  {\"name\":\"big\",\"definition_type\":\"DERIVED\",\"type\":\"BIGINT\",\"value_shape\":\"SCALAR\",\"expression\":\"add(b, 1)\",\"output_policy\":\"OUTPUT\"}\n"
            + "]}\n";

    public static Map<String, List<?>> row() {
        Map<String, List<?>> row = new LinkedHashMap<String, List<?>>();
        row.put("x", new ArrayList<Integer>(Jdk8Compat.listOf(1, 2, 1)));
        row.put("t", Jdk8Compat.listOf(1));
        row.put("b", Jdk8Compat.listOf(7));
        return row;
    }

    @Test
    public void snapshotsStayStableAndBorrowedOutputsAreDetached() {
        Map<String, List<?>> input = row();
        OfflineBatchGenerateRequest snapshot = new OfflineBatchGenerateRequest(
                "snapshot", Jdk8Compat.<Map<String, List<?>>>listOf(input));
        OfflineBatchGenerateRequest borrowed = OfflineBatchGenerateRequest.borrowed(
                "borrowed", Jdk8Compat.<Map<String, List<?>>>listOf(input));
        assertSame(input.get("x"), borrowed.rows().get(0).get("x"));
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, InitOptions.offline("test"));
        List<Map<String, List<?>>> first = engine.generateBatch(borrowed).rows();
        assertEquals(Jdk8Compat.listOf(1, 1), first.get(0).get("picked"));
        assertEquals(Jdk8Compat.listOf(2), first.get(0).get("count"));
        assertEquals(Jdk8Compat.listOf(8L), first.get(0).get("big"));
        assertEquals(Jdk8Compat.listOf(1, 2, 1), input.get("x"));
        input.get("x").clear();
        assertEquals(first, engine.generateBatch(snapshot).rows());
        assertEquals(Jdk8Compat.listOf(1, 1), first.get(0).get("picked"));
        assertThrows(UnsupportedOperationException.class, first::clear);
        assertThrows(UnsupportedOperationException.class, first.get(0)::clear);
        assertThrows(UnsupportedOperationException.class, first.get(0).get("picked")::clear);
    }

    @Test
    public void borrowedSingleAndBatchKeepRowsAndConcurrentRequestIsolation() throws Exception {
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, InitOptions.offline("concurrent"));
        Map<String, List<?>> row1 = row(), row2 = row();
        row2.put("t", Jdk8Compat.listOf(2));
        OfflineBatchGenerateRequest request = OfflineBatchGenerateRequest.borrowed(
                "batch", Jdk8Compat.<Map<String, List<?>>>listOf(row1, row2));
        List<Map<String, List<?>>> expected = engine.generateBatch(request).rows();
        assertEquals(expected.get(0), engine.generate(OfflineGenerateRequest.borrowed("single", row1)).featureValues());
        assertEquals(Jdk8Compat.listOf(2), expected.get(1).get("picked"));
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            List<Callable<List<Map<String, List<?>>>>> calls = new ArrayList<Callable<List<Map<String, List<?>>>>>();
            for (int i = 0; i < 16; i++) calls.add(() -> engine.generateBatch(request).rows());
            for (Future<List<Map<String, List<?>>>> future : executor.invokeAll(calls)) {
                assertEquals(expected, future.get());
            }
        } finally {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    public void traceRetainsEveryIntermediateResult() {
        AtomicReference<ExecutionResult> trace = new AtomicReference<ExecutionResult>();
        AtomicReference<PhysicalPlan> plan = new AtomicReference<PhysicalPlan>();
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, InitOptions.builder()
                .environment(com.example.featuredag.physical.ExecutionEnvironment.OFFLINE)
                .runtimeTraceObserver((id, physical, result) -> { plan.set(physical); trace.set(result); }).build());
        engine.generateBatch(OfflineBatchGenerateRequest.borrowed(
                "trace", Jdk8Compat.<Map<String, List<?>>>listOf(row())));
        assertEquals(plan.get().nodes().size(), trace.get().nodeStates().size());
        trace.get().nodeStates().values().forEach(state -> assertNotNull(state.resultHandle()));
    }

    @Test
    public void publicResultConstructorStillSnapshotsExternalContainers() {
        Map<String, List<?>> input = row();
        OfflineBatchGenerateResult result = new OfflineBatchGenerateResult(
                "external", Jdk8Compat.<Map<String, List<?>>>listOf(input));
        input.get("x").clear();
        input.clear();
        assertEquals(Jdk8Compat.listOf(1, 2, 1), result.rows().get(0).get("x"));
    }

    @Test
    public void singleAndBatchConstructorsSelectSnapshotOrBorrowing() {
        Map<String, List<?>> input = row();
        OfflineGenerateRequest singleSnapshot = new OfflineGenerateRequest("single-snapshot", input);
        OfflineGenerateRequest singleBorrowed = OfflineGenerateRequest.borrowed("single-borrowed", input);
        OfflineBatchGenerateRequest batchSnapshot = new OfflineBatchGenerateRequest(
                "batch-snapshot", Jdk8Compat.<Map<String, List<?>>>listOf(input));
        OfflineBatchGenerateRequest batchBorrowed = OfflineBatchGenerateRequest.borrowed(
                "batch-borrowed", Jdk8Compat.<Map<String, List<?>>>listOf(input));
        assertSame(input.get("x"), singleBorrowed.rowValues().get("x"));
        assertSame(input.get("x"), batchBorrowed.rows().get(0).get("x"));
        input.get("x").clear();
        input.put("t", Jdk8Compat.listOf(2));
        assertEquals(Jdk8Compat.listOf(1, 2, 1), singleSnapshot.rowValues().get("x"));
        assertEquals(Jdk8Compat.listOf(1), singleSnapshot.rowValues().get("t"));
        assertEquals(Jdk8Compat.listOf(1, 2, 1), batchSnapshot.rows().get(0).get("x"));
        assertEquals(Jdk8Compat.listOf(1), batchSnapshot.rows().get(0).get("t"));
        // 请求尚未执行，可观察借用视图与快照的差异；实际执行期间输入必须稳定。
        assertTrue(singleBorrowed.rowValues().get("x").isEmpty());
        assertEquals(Jdk8Compat.listOf(2), singleBorrowed.rowValues().get("t"));
        assertTrue(batchBorrowed.rows().get(0).get("x").isEmpty());
        assertEquals(Jdk8Compat.listOf(2), batchBorrowed.rows().get(0).get("t"));
    }

    @Test
    public void bigintSequenceKeepsExactConversionAndRejectsFractions() {
        String config = CONFIG.replace("\"type\":\"INT\"", "\"type\":\"BIGINT\"");
        FeatureDagEngine engine = FeatureDagEngine.init(config, InitOptions.offline("bigint"));
        Map<String, List<?>> input = row();
        input.put("x", Jdk8Compat.listOf(1L, 2L, 1L));
        assertEquals(Jdk8Compat.listOf(1L, 1L),
                engine.generate(OfflineGenerateRequest.borrowed("longs", input)).featureValues().get("picked"));
        input.put("x", Jdk8Compat.<Object>listOf(1L, 2, 1.0));
        assertEquals(Jdk8Compat.listOf(1L, 1L),
                engine.generate(OfflineGenerateRequest.borrowed("mixed", input)).featureValues().get("picked"));
        input.put("x", Jdk8Compat.<Object>listOf(1L, 2.5));
        assertThrows(FeatureGenerationException.class,
                () -> engine.generate(OfflineGenerateRequest.borrowed("invalid", input)));
    }
}
