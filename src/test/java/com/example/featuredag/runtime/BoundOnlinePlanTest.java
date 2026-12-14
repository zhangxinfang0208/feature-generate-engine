package com.example.featuredag.runtime;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.definition.ValueShape;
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
        return new PhysicalNode(id, List.of(id),
                literal ? ExecutorType.LITERAL : ExecutorType.SPECIALIZED,
                literal ? PhysicalExecutorIds.LITERAL : "reader",
                ExecutionStage.REQUEST_SHARED, ExecutionMode.REQUEST, ValueShape.SCALAR,
                inputs, slot, CachePolicy.NONE, MaterializationPolicy.LAZY, Map.of("value", 13));
    }

    @Test
    public void validatesOnceAndSupportsNamedSlotAccessByExtensions() {
        var validations = new AtomicInteger();
        var executors = new PhysicalExecutorRegistry().register("reader", new PhysicalExecutor() {
            @Override public void validate(PhysicalNode node) { validations.incrementAndGet(); }
            @Override public ValueHandle execute(PhysicalNode node, ExecutionContext ctx, RuntimeNodeState state) {
                return ctx.resultSlots().get(node.inputSlots().getFirst());
            }
        });
        var runtime = new DagRuntime(OperatorRegistry.standard(), executors);
        var plan = new PhysicalPlan("p", ExecutionEnvironment.ONLINE,
                List.of(node("l", "arbitrary", List.of(), true),
                        node("s", "out", List.of("arbitrary"), false)), Map.of("n", "out"));
        var bound = runtime.bindOnline(plan);
        assertEquals(1, validations.get());
        for (int i = 0; i < 3; i++) {
            var ctx = ExecutionContext.onlineRequest("x", Map.of(), List.of());
            var slots = i == 0 ? ctx.resultSlots() : null;
            var result = bound.execute(ctx);
            assertEquals(13, result.feature("n").raw());
            assertEquals(List.of("arbitrary", "out"), List.copyOf(ctx.resultSlots().keySet()));
            if (slots != null) assertSame(slots, ctx.resultSlots());
            assertEquals(2, result.nodeStates().size());
        }
        assertEquals(1, validations.get());
        assertThrows(IllegalArgumentException.class, () -> bound.execute(ExecutionContext.offlineRow("x", Map.of())));
    }

    @Test
    public void refusesDanglingOrDuplicateSlotsBeforeExecution() {
        var runtime = new DagRuntime(OperatorRegistry.standard());
        var l = node("l", "slot:50", List.of(), true);
        var bad = node("ref", "next", List.of("unknown"), true);
        for (var nodes : List.of(List.of(l, l), List.of(l, bad), List.of(l))) {
            var p = new PhysicalPlan("p", ExecutionEnvironment.ONLINE, nodes,
                    Map.of("x", nodes.size() == 1 ? "absent" : "slot:50"));
            assertThrows(IllegalArgumentException.class, () -> runtime.bindOnline(p));
        }
    }

    @Test
    public void boundAndUnboundPlansAgreeOnNativeAdapterSingleAndMissingRows() {
        var cfg = """
                {"feature_set_name":"bind","version":"1","features":[
                  {"definition_type":"BASE","name":"s","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
                  {"definition_type":"BASE","name":"k","type":"STRING","entity_scopes":["ITEM"]},
                  {"definition_type":"DERIVED","name":"n","type":"INT","expression":"get_seq_length(find_indices(s,k))","dft":-1},
                  {"definition_type":"DERIVED","name":"total","type":"INT","expression":"get_seq_length(s)"}
                ]}
                """;
        var captured = new AtomicReference<PhysicalPlan>();
        var e = FeatureDagEngine.init(cfg, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .propagateMissingInputs(true).runtimeTraceObserver((id, p, result) -> captured.set(p)).build());
        e.generate(new OnlineGenerateRequest("t", Map.of("s", List.of("a")), List.of(Map.of("k", List.of("a")))));
        var runtime = new DagRuntime(OperatorRegistry.standard(),
                PhysicalExecutorRegistry.standard(SequenceIndexRegistry.standard()), true);
        var plan = captured.get();
        var bound = runtime.bindOnline(plan);
        var ctx = request();
        var actual = bound.execute(ctx);
        var expected = runtime.execute(plan, request());
        assertEquals(List.of(2, -1, 0), actual.feature("n").raw());
        assertEquals(3, actual.feature("total").raw());
        assertEquals(expected.featureOutputs(), actual.featureOutputs());
        assertEquals(plan.nodes().size(), ctx.resultSlots().size());
        for (var node : plan.nodes()) {
            String id = node.physicalNodeId();
            assertEquals(expected.nodeStates().get(id).operatorInvocationKind(),
                    actual.nodeStates().get(id).operatorInvocationKind());
            assertSame(actual.nodeStates().get(id).resultHandle(), ctx.resultSlots().get(node.outputSlot()));
        }
    }

    private static ExecutionContext request() {
        return ExecutionContext.onlineRequest("r", Map.of("s", List.of("a", "b", "a")),
                List.of(Map.of("k", "a"), Map.of(), Map.of("k", "c")));
    }
}
