package com.example.featuredag.runtime;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.internal.Jdk8Compat;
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
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class SequenceMatchInputTest {
    private static final List<Map<String, Object>> ITEMS = Jdk8Compat.listOf(
            Jdk8Compat.<String, Object>mapOf("k", "a"),
            Jdk8Compat.<String, Object>mapOf("k", "b"),
            Jdk8Compat.<String, Object>mapOf("k", "c"));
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
        AtomicReference<PhysicalPlan> captured = new AtomicReference<>();
        String count = "get_seq_length(find_indices(s,k))";
        String config = String.format(
                "{\"feature_set_name\":\"match\",\"version\":\"1\",\"features\":[\n"
                        + "  {\"name\":\"s\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
                        + "  {\"name\":\"k\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},\n"
                        + "  {\"name\":\"n\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"%s\"%s}\n"
                        + "]}\n",
                hit ? "min(" + count + ",1)" : count,
                fallback ? ",\"dft\":-7" : "");
        FeatureDagEngine engine = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .onlineSequenceFusion(true).runtimeTraceObserver((id, p, r) -> captured.set(p)).build());
        engine.generate(new OnlineGenerateRequest("r",
                Jdk8Compat.<String, List<?>>mapOf("s", Jdk8Compat.listOf("a")),
                Jdk8Compat.<Map<String, List<?>>>listOf(
                        Jdk8Compat.<String, List<?>>mapOf("k", Jdk8Compat.listOf("a")))));
        assertTrue(captured.get().nodes().stream().anyMatch(n -> n.executorType() == ExecutorType.SPECIALIZED));
        return captured.get();
    }

    @Test
    public void executorRequiresTypedMatchMode() {
        PhysicalNode n = plan(true, false).nodes().stream()
                .filter(node -> node.executorType() == ExecutorType.SPECIALIZED)
                .findFirst()
                .orElseThrow(NoSuchElementException::new);
        assertSame(SequenceMatchMode.PRESENCE, n.executorConfig().get("matchMode"));
        SequenceMatchExecutor executor = new SequenceMatchExecutor();
        for (Map<String, Object> config : Jdk8Compat.<Map<String, Object>>listOf(
                Jdk8Compat.<String, Object>mapOf("sourceOperator", "find_indices"),
                Jdk8Compat.<String, Object>mapOf("sourceOperator", "find_indices", "matchMode", "PRESENCE"),
                Jdk8Compat.<String, Object>mapOf("sourceOperator", "find_indices", "matchMode", true))) {
            PhysicalNode invalid = new PhysicalNode(n.physicalNodeId(), n.logicalNodeIds(), n.executorType(),
                    n.executorId(), n.executionStage(), n.executionMode(), n.logicalValueShape(), n.inputSlots(),
                    n.outputSlot(), n.cachePolicy(), n.materializationPolicy(), Jdk8Compat.copyOfMap(config));
            assertThrows(IllegalArgumentException.class, () -> executor.validate(invalid));
        }
    }

    @Test
    public void viewsWorkInFirstScanAndIndexForSingleAndGroupedRequests() {
        DagRuntime runtime = new DagRuntime(OperatorRegistry.standard());
        for (boolean hit : Jdk8Compat.listOf(false, true)) {
            PhysicalPlan plan = plan(hit, false);
            List<Integer> expected = Jdk8Compat.listOf(hit ? 1 : 2, 1, 0);
            for (boolean bound : Jdk8Compat.listOf(false, true)) {
                ExecutionContext one = ExecutionContext.onlineRequest(
                        "r", Jdk8Compat.<String, Object>mapOf("s", VIEW), ITEMS);
                ExecutionResult result = bound ? runtime.bindOnline(plan).execute(one) : runtime.execute(plan, one);
                assertEquals(expected, result.feature("n").raw());
                ExecutionContext groups = ExecutionContext.onlineBatch("batch", Jdk8Compat.listOf("a", "b"),
                        Jdk8Compat.listOf(
                                Jdk8Compat.<String, Object>mapOf("s", VIEW),
                                Jdk8Compat.<String, Object>mapOf("s", Jdk8Compat.listOf("c"))),
                        Jdk8Compat.listOf(ITEMS, ITEMS));
                ExecutionResult batch = bound ? runtime.bindOnline(plan).execute(groups) : runtime.execute(plan, groups);
                assertEquals(Jdk8Compat.listOf(hit ? 1 : 2, 1, 0, 0, 0, 1), batch.feature("n").raw());
            }
        }
    }

    @Test
    public void healthyViewRowsNeverFallBack() {
        DagRuntime runtime = new DagRuntime(OperatorRegistry.standard());
        ExecutionResult result = runtime.bindOnline(plan(false, true)).execute(
                ExecutionContext.onlineRequest("r", Jdk8Compat.<String, Object>mapOf("s", VIEW), ITEMS));
        assertEquals(Jdk8Compat.listOf(2, 1, 0), result.feature("n").raw());
    }

    @Test
    public void missingSlotIsAPlanErrorForEitherInputEvenWithDefault() {
        DagRuntime runtime = new DagRuntime(OperatorRegistry.standard());
        PhysicalPlan plan = plan(false, true);
        for (int input : Jdk8Compat.listOf(0, 1)) {
            List<PhysicalNode> nodes = Jdk8Compat.<PhysicalNode>toList(plan.nodes().stream().map(n -> {
                if (n.executorType() != ExecutorType.SPECIALIZED) return n;
                List<String> slots = new ArrayList<>(n.inputSlots());
                slots.set(input, "absent");
                return new PhysicalNode(n.physicalNodeId(), n.logicalNodeIds(), n.executorType(),
                        n.executorId(), n.executionStage(), n.executionMode(), n.logicalValueShape(), slots,
                        n.outputSlot(), n.cachePolicy(), n.materializationPolicy(), n.executorConfig());
            }));
            PhysicalPlan bad = new PhysicalPlan("bad", plan.environment(), nodes, plan.outputFeatureSlots());
            ExecutionContext ctx = ExecutionContext.onlineRequest(
                    "r", Jdk8Compat.<String, Object>mapOf("s", Jdk8Compat.listOf("b")), ITEMS);
            IllegalStateException error = assertThrows(IllegalStateException.class, () -> runtime.execute(bad, ctx));
            assertEquals("Input slot not available: absent", error.getMessage());
            assertThrows(IllegalArgumentException.class, () -> runtime.bindOnline(bad));
        }
    }
}
