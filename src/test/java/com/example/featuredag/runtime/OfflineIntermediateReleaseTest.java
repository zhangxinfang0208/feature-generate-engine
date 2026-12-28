package com.example.featuredag.runtime;

import com.example.featuredag.api.*;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.PhysicalPlan;
import org.junit.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class OfflineIntermediateReleaseTest {
    @Test
    public void releasedAndRetainedExecutionHaveIdenticalOutputsAndRootValues() {
        AtomicReference<PhysicalPlan> captured = new AtomicReference<>();
        FeatureDagEngine engine = FeatureDagEngine.init(OfflineBorrowedInputTest.CONFIG, InitOptions.builder()
                .environment(com.example.featuredag.physical.ExecutionEnvironment.OFFLINE)
                .runtimeTraceObserver((id, plan, result) -> captured.set(plan)).build());
        engine.generateBatch(OfflineBatchGenerateRequest.borrowed(
                "plan", Jdk8Compat.listOf(OfflineBorrowedInputTest.row())));
        PhysicalPlan plan = captured.get();
        ExecutionContext retainedContext = ExecutionContext.offlineBatch("retain",
                Jdk8Compat.listOf(Jdk8Compat.<String, Object>mapOf(
                        "x", Jdk8Compat.listOf(1, 2, 1), "t", 1, "b", 7L)));
        ExecutionContext releasedContext = ExecutionContext.offlineBatch("release",
                Jdk8Compat.listOf(Jdk8Compat.<String, Object>mapOf(
                        "x", Jdk8Compat.listOf(1, 2, 1), "t", 1, "b", 7L)));
        DagRuntime runtime = new DagRuntime(OperatorRegistry.standard());
        Map<String, RuntimeNodeState> publicStates = retainedContext.nodeStates();
        Map<String, ValueHandle> publicSlots = retainedContext.resultSlots();
        ExecutionResult retained = runtime.execute(plan, retainedContext);
        assertSame(publicStates, retainedContext.nodeStates());
        assertSame(publicSlots, retainedContext.resultSlots());
        assertEquals(plan.nodes().size(), publicStates.size());
        assertTrue(plan.peakLiveSlots() >= plan.outputFeatureSlots().values().stream().distinct().count());
        assertTrue(plan.peakLiveSlots() <= plan.nodes().size());
        ExecutionResult released = runtime.execute(plan, releasedContext, false);
        ExternalValueMaterializer materializer = new ExternalValueMaterializer();
        for (String feature : plan.outputFeatureSlots().keySet()) {
            assertEquals(materializer.materialize(retained.feature(feature)), materializer.materialize(released.feature(feature)));
        }
        assertEquals(new java.util.HashSet<>(plan.outputFeatureSlots().values()), releasedContext.resultSlots().keySet());
        for (int i = 0; i < plan.nodes().size(); i++) {
            for (PhysicalPlan.SlotRelease release : plan.releasesAfterNode(i)) {
                assertNull(released.nodeStates().get(release.physicalNodeId()).resultHandle());
                assertNotNull(retained.nodeStates().get(release.physicalNodeId()).resultHandle());
            }
        }
    }
}
