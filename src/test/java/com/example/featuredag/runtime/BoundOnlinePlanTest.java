package com.example.featuredag.runtime;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.CachePolicy;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.ExecutionMode;
import com.example.featuredag.physical.ExecutionStage;
import com.example.featuredag.physical.ExecutorType;
import com.example.featuredag.physical.MaterializationPolicy;
import com.example.featuredag.physical.PhysicalExecutorIds;
import com.example.featuredag.physical.PhysicalNode;
import com.example.featuredag.physical.PhysicalPlan;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class BoundOnlinePlanTest {
    private static PhysicalNode node(String id, String slot, List<String> inputs, boolean literal) {
        return new PhysicalNode(id, Jdk8Compat.listOf(id),
                literal ? ExecutorType.LITERAL : ExecutorType.SPECIALIZED,
                literal ? PhysicalExecutorIds.LITERAL : "reader",
                ExecutionStage.REQUEST_SHARED, ExecutionMode.REQUEST, ValueShape.SCALAR,
                inputs, slot, CachePolicy.NONE, MaterializationPolicy.LAZY,
                Jdk8Compat.<String, Object>mapOf("value", 13));
    }

    @Test
    public void validatesOnceAndSupportsNamedSlotAccessByExtensions() {
        AtomicInteger validations = new AtomicInteger();
        PhysicalExecutorRegistry executors = new PhysicalExecutorRegistry().register("reader", new PhysicalExecutor() {
            @Override public void validate(PhysicalNode node) { validations.incrementAndGet(); }
            @Override public ValueHandle execute(PhysicalNode node, ExecutionContext ctx, RuntimeNodeState state) {
                return ctx.resultSlots().get(Jdk8Compat.first(node.inputSlots()));
            }
        });
        DagRuntime runtime = new DagRuntime(OperatorRegistry.standard(), executors);
        PhysicalPlan plan = new PhysicalPlan("p", ExecutionEnvironment.ONLINE,
                Jdk8Compat.listOf(node("l", "arbitrary", Jdk8Compat.<String>listOf(), true),
                        node("s", "out", Jdk8Compat.listOf("arbitrary"), false)),
                Jdk8Compat.mapOf("n", "out"));
        DagRuntime.BoundOnlinePlan bound = runtime.bindOnline(plan);
        assertEquals(1, validations.get());
        for (int i = 0; i < 3; i++) {
            ExecutionContext ctx = ExecutionContext.onlineRequest("x",
                    Jdk8Compat.<String, Object>mapOf(), Jdk8Compat.<Map<String, Object>>listOf());
            Map<String, ValueHandle> slots = i == 0 ? ctx.resultSlots() : null;
            ExecutionResult result = bound.execute(ctx);
            assertEquals(13, result.feature("n").raw());
            assertEquals(Jdk8Compat.listOf("arbitrary", "out"),
                    Jdk8Compat.copyOfList(ctx.resultSlots().keySet()));
            if (slots != null) assertSame(slots, ctx.resultSlots());
            assertEquals(2, result.nodeStates().size());
        }
        assertEquals(1, validations.get());
        assertThrows(IllegalArgumentException.class, () -> bound.execute(
                ExecutionContext.offlineRow("x", Jdk8Compat.<String, Object>mapOf())));
    }

    @Test
    public void refusesDanglingOrDuplicateSlotsBeforeExecution() {
        DagRuntime runtime = new DagRuntime(OperatorRegistry.standard());
        PhysicalNode l = node("l", "slot:50", Jdk8Compat.<String>listOf(), true);
        PhysicalNode bad = node("ref", "next", Jdk8Compat.listOf("unknown"), true);
        for (List<PhysicalNode> nodes : Jdk8Compat.<List<PhysicalNode>>listOf(
                Jdk8Compat.listOf(l, l), Jdk8Compat.listOf(l, bad), Jdk8Compat.listOf(l))) {
            PhysicalPlan p = new PhysicalPlan("p", ExecutionEnvironment.ONLINE, nodes,
                    Jdk8Compat.mapOf("x", nodes.size() == 1 ? "absent" : "slot:50"));
            assertThrows(IllegalArgumentException.class, () -> runtime.bindOnline(p));
        }
    }

    @Test
    public void boundAndUnboundPlansAgreeOnNativeAdapterSingleAndMissingRows() {
        String cfg = ""
                + "{\"feature_set_name\":\"bind\",\"version\":\"1\",\"features\":[\n"
                + "  {\"definition_type\":\"BASE\",\"name\":\"s\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
                + "  {\"definition_type\":\"BASE\",\"name\":\"k\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},\n"
                + "  {\"definition_type\":\"DERIVED\",\"name\":\"n\",\"type\":\"INT\",\"expression\":\"get_seq_length(find_indices(s,k))\",\"dft\":-1},\n"
                + "  {\"definition_type\":\"DERIVED\",\"name\":\"total\",\"type\":\"INT\",\"expression\":\"get_seq_length(s)\"}\n"
                + "]}\n";
        AtomicReference<PhysicalPlan> captured = new AtomicReference<>();
        FeatureDagEngine e = FeatureDagEngine.init(cfg, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .propagateMissingInputs(true).runtimeTraceObserver((id, p, result) -> captured.set(p)).build());
        e.generate(new OnlineGenerateRequest("t",
                Jdk8Compat.<String, List<?>>mapOf("s", Jdk8Compat.listOf("a")),
                Jdk8Compat.<Map<String, List<?>>>listOf(
                        Jdk8Compat.<String, List<?>>mapOf("k", Jdk8Compat.listOf("a")))));
        DagRuntime runtime = new DagRuntime(OperatorRegistry.standard(),
                PhysicalExecutorRegistry.standard(SequenceIndexRegistry.standard()), true);
        PhysicalPlan plan = captured.get();
        DagRuntime.BoundOnlinePlan bound = runtime.bindOnline(plan);
        ExecutionContext ctx = request();
        ExecutionResult actual = bound.execute(ctx);
        ExecutionResult expected = runtime.execute(plan, request());
        assertEquals(Jdk8Compat.listOf(2, -1, 0), actual.feature("n").raw());
        assertEquals(3, actual.feature("total").raw());
        assertEquals(expected.featureOutputs(), actual.featureOutputs());
        assertEquals(plan.nodes().size(), ctx.resultSlots().size());
        for (PhysicalNode node : plan.nodes()) {
            String id = node.physicalNodeId();
            assertEquals(expected.nodeStates().get(id).operatorInvocationKind(),
                    actual.nodeStates().get(id).operatorInvocationKind());
            assertSame(actual.nodeStates().get(id).resultHandle(), ctx.resultSlots().get(node.outputSlot()));
        }
    }

    private static ExecutionContext request() {
        return ExecutionContext.onlineRequest("r",
                Jdk8Compat.<String, Object>mapOf("s", Jdk8Compat.listOf("a", "b", "a")),
                Jdk8Compat.listOf(
                        Jdk8Compat.<String, Object>mapOf("k", "a"),
                        Jdk8Compat.<String, Object>mapOf(),
                        Jdk8Compat.<String, Object>mapOf("k", "c")));
    }
}
