package com.example.featuredag.runtime;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.SequenceMatchMode;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.ExecutorType;
import com.example.featuredag.physical.PhysicalNode;
import com.example.featuredag.physical.PhysicalPlan;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class SequenceMatchInputTest {
    private static final List<Map<String, Object>> ITEMS =
            List.of(Map.of("k", "a"), Map.of("k", "b"), Map.of("k", "c"));
    private static final OperatorSequence VIEW = new OperatorSequence() {
        private final String[] base = {"a", "c", "b", "a"};
        private final int[] selected = {3, 2, 0};
        @Override public int size() { return selected.length; }
        @Override public Object elementAt(int index) { return base[selected[index]]; }
        @Override public OperatorSequence filterByColumn(String column, Object value) {
            throw new UnsupportedOperationException();
        }
    };

    private static PhysicalPlan plan(boolean hit, boolean fallback) {
        var captured = new AtomicReference<PhysicalPlan>();
        String count = "get_seq_length(find_indices(s,k))";
        String config = """
                {"feature_set_name":"match","version":"1","features":[
                  {"name":"s","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
                  {"name":"k","definition_type":"BASE","type":"STRING","entity_scopes":["ITEM"]},
                  {"name":"n","definition_type":"DERIVED","type":"INT","expression":"%s"%s}
                ]}
                """.formatted(hit ? "min(" + count + ",1)" : count, fallback ? ",\"dft\":-7" : "");
        var engine = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .onlineSequenceFusion(true).runtimeTraceObserver((id, p, r) -> captured.set(p)).build());
        engine.generate(new OnlineGenerateRequest("r", Map.of("s", List.of("a")),
                List.of(Map.of("k", List.of("a")))));
        assertTrue(captured.get().nodes().stream().anyMatch(n -> n.executorType() == ExecutorType.SPECIALIZED));
        return captured.get();
    }

    @Test
    public void executorRequiresTypedMatchMode() {
        var n = plan(true, false).nodes().stream()
                .filter(node -> node.executorType() == ExecutorType.SPECIALIZED).findFirst().orElseThrow();
        assertSame(SequenceMatchMode.PRESENCE, n.executorConfig().get("matchMode"));
        var executor = new SequenceMatchExecutor();
        for (Map<String, ?> config : List.of(
                Map.of("sourceOperator", "find_indices"),
                Map.of("sourceOperator", "find_indices", "matchMode", "PRESENCE"),
                Map.of("sourceOperator", "find_indices", "matchMode", true))) {
            var invalid = new PhysicalNode(n.physicalNodeId(), n.logicalNodeIds(), n.executorType(),
                    n.executorId(), n.executionStage(), n.executionMode(), n.logicalValueShape(), n.inputSlots(),
                    n.outputSlot(), n.cachePolicy(), n.materializationPolicy(), Map.copyOf(config));
            assertThrows(IllegalArgumentException.class, () -> executor.validate(invalid));
        }
    }

    @Test
    public void viewsWorkInFirstScanAndIndexForSingleAndGroupedRequests() {
        var runtime = new DagRuntime(OperatorRegistry.standard());
        for (boolean hit : List.of(false, true)) {
            var plan = plan(hit, false);
            var expected = List.of(hit ? 1 : 2, 1, 0);
            for (boolean bound : List.of(false, true)) {
                var one = ExecutionContext.onlineRequest("r", Map.of("s", VIEW), ITEMS);
                var result = bound ? runtime.bindOnline(plan).execute(one) : runtime.execute(plan, one);
                assertEquals(expected, result.feature("n").raw());
                var groups = ExecutionContext.onlineBatch("batch", List.of("a", "b"),
                        List.of(Map.of("s", VIEW), Map.of("s", List.of("c"))), List.of(ITEMS, ITEMS));
                var batch = bound ? runtime.bindOnline(plan).execute(groups) : runtime.execute(plan, groups);
                assertEquals(List.of(hit ? 1 : 2, 1, 0, 0, 0, 1), batch.feature("n").raw());
            }
        }
    }

    @Test
    public void healthyViewRowsNeverFallBack() {
        var runtime = new DagRuntime(OperatorRegistry.standard());
        var result = runtime.bindOnline(plan(false, true)).execute(
                ExecutionContext.onlineRequest("r", Map.of("s", VIEW), ITEMS));
        assertEquals(List.of(2, 1, 0), result.feature("n").raw());
    }

    @Test
    public void missingSlotIsAPlanErrorForEitherInputEvenWithDefault() {
        var runtime = new DagRuntime(OperatorRegistry.standard());
        var plan = plan(false, true);
        for (int input : List.of(0, 1)) {
            var nodes = plan.nodes().stream().map(n -> {
                if (n.executorType() != ExecutorType.SPECIALIZED) return n;
                var slots = new ArrayList<>(n.inputSlots());
                slots.set(input, "absent");
                return new PhysicalNode(n.physicalNodeId(), n.logicalNodeIds(), n.executorType(),
                        n.executorId(), n.executionStage(), n.executionMode(), n.logicalValueShape(), slots,
                        n.outputSlot(), n.cachePolicy(), n.materializationPolicy(), n.executorConfig());
            }).toList();
            var bad = new PhysicalPlan("bad", plan.environment(), nodes, plan.outputFeatureSlots());
            var ctx = ExecutionContext.onlineRequest("r", Map.of("s", List.of("b")), ITEMS);
            var error = assertThrows(IllegalStateException.class, () -> runtime.execute(bad, ctx));
            assertEquals("Input slot not available: absent", error.getMessage());
            assertThrows(IllegalArgumentException.class, () -> runtime.bindOnline(bad));
        }
    }
}
