package com.example.featuredag.planning;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.logical.FeatureOutputNode;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.logical.NodeInput;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.operator.OperatorRegistry;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Keeps optimization facts outside logical nodes. The logical node model stays
 * small and semantic; planner-only facts have their own lifecycle.
 *
 * 规划层（L1→L2 之间）：只读分析逻辑 DAG（C8），
 * 引用计数、可达根、缓存资格与规模估算等事实全部外置在 NodePlanningMetadata，
 * 绝不回写逻辑节点，保证逻辑模型保持小且语义化。
 */
public final class LogicalDagOptimizer {
    private static final long ESTIMATED_SEQUENCE_BYTES = 4_096L;
    private static final long ESTIMATED_INDEX_BYTES = 2_048L;
    private static final long ESTIMATED_SCALAR_BYTES = 8L;

    private final OperatorRegistry operatorRegistry;

    public LogicalDagOptimizer() {
        this(OperatorRegistry.standard());
    }

    public LogicalDagOptimizer(OperatorRegistry operatorRegistry) {
        this.operatorRegistry = Objects.requireNonNull(operatorRegistry, "operatorRegistry");
    }

    public OptimizedLogicalPlan analyze(LogicalDag dag) {
        // 全图事实先独立计算，再按拓扑序汇总到每个节点，便于新增规划指标而不污染逻辑模型。
        Map<String, Integer> referenceCounts = computeReferenceCounts(dag);
        Map<String, Set<String>> reachableRoots = computeReachableRoots(dag);
        Map<String, Boolean> failureRecoveryRequired = computeFailureRecoveryRequired(dag);
        Map<String, NodePlanningMetadata> result = new LinkedHashMap<>();

        for (String nodeId : dag.topologicalOrder()) {
            LogicalNode node = dag.node(nodeId);
            // C8：这里只计算物理规划需要的“事实”，不把规模或缓存资格写回逻辑节点。
            boolean cacheEligible = true;
            long estimatedSize;
            switch (node.valueShape()) {
                case SEQUENCE:
                    estimatedSize = ESTIMATED_SEQUENCE_BYTES;
                    break;
                case INDEX:
                    estimatedSize = ESTIMATED_INDEX_BYTES;
                    break;
                default:
                    estimatedSize = ESTIMATED_SCALAR_BYTES;
                    break;
            }

            if (node instanceof OperatorNode) {
                OperatorNode operator = (OperatorNode) node;
                OperatorDefinition definition = operatorRegistry.find(operator.operatorName()).orElse(null);
                if (definition == null) {
                    // 注册表缺失时保守禁用缓存；真正的未知算子通常已在逻辑构建阶段被拒绝。
                    cacheEligible = false;
                } else {
                    // 只有确定且无副作用的求值才允许复用，避免缓存改变可观察语义。
                    cacheEligible = definition.deterministic() && definition.sideEffectFree();
                }
            }

            result.put(nodeId, new NodePlanningMetadata(
                    referenceCounts.getOrDefault(nodeId, 0),
                    reachableRoots.getOrDefault(nodeId, Jdk8Compat.<String>setOf()),
                    cacheEligible,
                    estimatedSize,
                    failureRecoveryRequired.getOrDefault(nodeId, false)));
        }
        // C8：分析产物是按逻辑节点索引的只读元数据表，物理层据此做融合/缓存决策
        return new OptimizedLogicalPlan(dag, new PlannerMetadata(result));
    }

    /**
     * 引用计数（C8）：统计每个逻辑节点被多少条输入边引用，
     * 是公共子表达式复用与融合安全性判断（C9 要求引用计数为 1）的依据。
     */
    private static Map<String, Integer> computeReferenceCounts(LogicalDag dag) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String nodeId : dag.nodes().keySet()) counts.put(nodeId, 0);
        for (LogicalNode node : dag.nodes().values()) {
            for (NodeInput input : node.inputs()) {
                counts.compute(input.nodeId(), (k, v) -> v == null ? 1 : v + 1);
            }
        }
        return counts;
    }

    /**
     * 可达根集合（C8）：一次反拓扑传播记录每个节点能被哪些根特征到达；
     * 供物理层判断节点在各输出路径上的价值与缓存范围。
     *
     * <p>输出本身（每个节点到其可达根集合的映射）最坏情况下总大小是 Θ(根数 × 节点数)——
     * 任何精确产出该结果的算法都受此下界约束，这里不是要突破这个界，只是把「按每个根各自
     * 反向遍历一遍共享祖先子图」的重复开销，压成一次遍历：拓扑序上消费者先于其输入被处理
     * （topologicalOrder 是生产者在前、消费者在后），反向遍历时每个节点在被处理完（即其自身
     * 及全部消费者贡献的可达根集合已经确定）后，才把这个集合并入它自己的全部输入节点，避免
     * 对被多个根共享的子图重复入栈/出栈。</p>
     */
    private static Map<String, Set<String>> computeReachableRoots(LogicalDag dag) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        for (String nodeId : dag.nodes().keySet()) result.put(nodeId, new LinkedHashSet<>());
        Set<String> roots = dag.rootNodeIds();
        List<String> order = dag.topologicalOrder();
        for (int index = order.size() - 1; index >= 0; index--) {
            String nodeId = order.get(index);
            Set<String> reachable = result.get(nodeId);
            if (roots.contains(nodeId)) reachable.add(nodeId);
            for (NodeInput input : dag.node(nodeId).inputs()) {
                result.get(input.nodeId()).addAll(reachable);
            }
        }
        return result;
    }

    /**
     * 从具有非 null 衍生默认值的特征边界反向传播恢复需求（C8）。
     * 只生成规划元数据，不修改逻辑节点；共享生产者只要服务一个可恢复边界就必须保留失败数据。
     */
    private static Map<String, Boolean> computeFailureRecoveryRequired(LogicalDag dag) {
        Map<String, Boolean> required = new LinkedHashMap<>();
        for (String nodeId : dag.nodes().keySet()) required.put(nodeId, false);
        List<String> order = dag.topologicalOrder();
        for (int index = order.size() - 1; index >= 0; index--) {
            String nodeId = order.get(index);
            LogicalNode node = dag.node(nodeId);
            boolean current = required.get(nodeId)
                    || (node instanceof FeatureOutputNode
                            && ((FeatureOutputNode) node).defaultValue() != null);
            required.put(nodeId, current);
            if (current) {
                for (NodeInput input : node.inputs()) required.put(input.nodeId(), true);
            }
        }
        return required;
    }
}
