package com.example.featuredag.physical;

import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.operator.OperatorRegistry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** C9/C10：初始化时从融合后的物理槽依赖构建。层内按原计划顺序排列，不保存请求状态。 */
public final class PhysicalNodeSchedule {
    private final List<Level> levels;
    private final int maxWidth;

    public static final class Level {
        private final List<Integer> nodes = new ArrayList<Integer>();
        private final List<PhysicalPlan.SlotRelease> releases = new ArrayList<PhysicalPlan.SlotRelease>();
        private final List<Integer> nodeView = Collections.unmodifiableList(nodes);
        private final List<PhysicalPlan.SlotRelease> releaseView = Collections.unmodifiableList(releases);

        private Level() {}
        public List<Integer> nodes() { return nodeView; }
        public List<PhysicalPlan.SlotRelease> releases() { return releaseView; }
    }

    public PhysicalNodeSchedule(PhysicalPlan plan, OperatorRegistry operators) {
        this(plan, operators, node -> false);
    }

    /** 专用节点能力由绑定计划时的实际执行器提供，物理层无需依赖运行时注册表。 */
    public PhysicalNodeSchedule(PhysicalPlan plan, OperatorRegistry operators,
            Predicate<PhysicalNode> parallelExecutor) {
        List<Level> built = new ArrayList<Level>();
        Map<String, Integer> produced = new HashMap<String, Integer>();
        Map<String, Integer> lastUse = new HashMap<String, Integer>();
        int floor = 0;
        int width = 0;
        for (int i = 0; i < plan.nodes().size(); i++) {
            PhysicalNode node = plan.nodes().get(i);
            boolean exclusive = requiresExclusiveExecution(node, operators, parallelExecutor);
            int level = exclusive ? built.size() : floor;
            for (String input : node.inputSlots()) {
                Integer upstream = produced.get(input);
                if (upstream == null) throw new IllegalArgumentException("Input slot not available: " + input);
                level = Math.max(level, upstream + 1);
            }
            if (exclusive) floor = level + 1;
            if (level == built.size()) built.add(new Level());
            Level current = built.get(level);
            current.nodes.add(i);
            width = Math.max(width, current.nodes.size());
            if (produced.put(node.outputSlot(), level) != null) {
                throw new IllegalArgumentException("Duplicate output slot: " + node.outputSlot());
            }
            lastUse.put(node.outputSlot(), level);
            for (String input : node.inputSlots()) {
                lastUse.put(input, Math.max(lastUse.get(input), level));
            }
        }
        // 最后一个消费者所在的层可能比计划中下标最大的消费者更深。
        Set<String> roots = new HashSet<String>(plan.outputFeatureSlots().values());
        for (PhysicalNode node : plan.nodes()) {
            String slot = node.outputSlot();
            if (!roots.contains(slot)) {
                built.get(lastUse.get(slot)).releases.add(
                        new PhysicalPlan.SlotRelease(slot, node.physicalNodeId()));
            }
        }
        levels = Collections.unmodifiableList(built);
        maxWidth = width;
    }

    private static boolean requiresExclusiveExecution(PhysicalNode node, OperatorRegistry operators,
            Predicate<PhysicalNode> parallelExecutor) {
        if (node.executorType() == ExecutorType.SPECIALIZED) return !parallelExecutor.test(node);
        if (node.executorType() != ExecutorType.GENERIC_OPERATOR) return false;
        Map<String, Object> config = node.executorConfig();
        String name = String.valueOf(config.get("operatorName"));
        return !independent(operators.require(String.valueOf(config.getOrDefault("singleKernelId", name))))
                || !independent(operators.require(String.valueOf(config.getOrDefault("batchKernelId", name))));
    }

    private static boolean independent(OperatorDefinition definition) {
        return definition.deterministic() && definition.sideEffectFree();
    }

    public int maxWidth() { return maxWidth; }
    public List<Level> levels() { return levels; }
}
