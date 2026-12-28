package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.logical.FeatureOutputNode;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.logical.NodeInput;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.logical.SourceNode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceMatchMode;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.physical.CachePolicy;
import com.example.featuredag.physical.ExecutionMode;
import com.example.featuredag.physical.ExecutionStage;
import com.example.featuredag.physical.MaterializationPolicy;
import com.example.featuredag.physical.PhysicalExecutorIds;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.List;
import java.util.Optional;

/** C8/C10：等值序列匹配规则共用的子图校验和计数执行器配置。 */
final class SequenceMatchSupport {
    private SequenceMatchSupport() {}

    /** C9：下标必须独占。计数是否可被消费由外层规则根据融合范围判断。 */
    static Optional<OperatorNode> matchPositionsForCount(
            OptimizedLogicalPlan optimized, OperatorRegistry operators, LogicalNode length) {
        LogicalDag dag = optimized.dag();
        if (!matches(optimized, operators, length, SequenceMatchSemantic.LENGTH, 1, ValueShape.SCALAR)) {
            return Optional.empty();
        }
        return matchPositions(optimized, operators, dag.node(length.inputs().get(0).nodeId()));
    }

    static Optional<OperatorNode> matchPositions(
            OptimizedLogicalPlan optimized, OperatorRegistry operators, LogicalNode pos) {
        LogicalDag dag = optimized.dag();
        if (!(pos instanceof OperatorNode) || !exclusive(optimized, pos)
                || !matches(optimized, operators, pos, SequenceMatchSemantic.POSITIONS, 2, ValueShape.SEQUENCE)) {
            return Optional.empty();
        }
        OperatorNode positions = (OperatorNode) pos;
        LogicalNode seq = dag.node(pos.inputs().get(0).nodeId());
        LogicalNode key = dag.node(pos.inputs().get(1).nodeId());
        if (!isStringSource(dag, seq, ValueShape.SEQUENCE) || seq.entityScopes().contains(EntityScope.ITEM)
                || !isStringSource(dag, key, ValueShape.SCALAR) || !key.entityScopes().contains(EntityScope.ITEM)) {
            return Optional.empty();
        }
        return Optional.of(positions);
    }

    // C9：按依赖顺序记录融合节点，最后一个节点保留输出槽，外部输入只有序列和候选键。
    static PhysicalRewrite rewrite(PhysicalRewriteRule rule, SequenceMatchMode mode,
            OperatorNode positions, List<String> consumed) {
        List<NodeInput> inputs = positions.inputs();
        return new PhysicalRewrite(rule.ruleId(), rule.priority(), 1L, Jdk8Compat.last(consumed),
                consumed, Jdk8Compat.listOf(inputs.get(0).nodeId(), inputs.get(1).nodeId()),
                PhysicalExecutorIds.SEQUENCE_MATCH,
                ExecutionStage.CANDIDATE_BATCH, ExecutionMode.BATCH, CachePolicy.NONE,
                MaterializationPolicy.LAZY, true,
                Jdk8Compat.<String, Object>mapOf("matchMode", mode, "sourceOperator", positions.operatorName()));
    }

    private static boolean isStringSource(LogicalDag dag, LogicalNode input, ValueShape shape) {
        return input.outputType() == DataType.STRING && isSource(dag, input, shape);
    }

    static boolean isSource(LogicalDag dag, LogicalNode input, ValueShape shape) {
        return input instanceof FeatureOutputNode && input.valueShape() == shape
                && dag.node(((FeatureOutputNode) input).producerNodeId()) instanceof SourceNode;
    }

    static boolean exclusive(OptimizedLogicalPlan plan, LogicalNode node) {
        return !plan.dag().rootNodeIds().contains(node.nodeId())
                && plan.metadata().node(node.nodeId()).referenceCount() == 1;
    }

    static boolean matches(OptimizedLogicalPlan plan, OperatorRegistry registry, LogicalNode node,
            SequenceMatchSemantic semantic, int arity, ValueShape shape) {
        return node.outputType() == DataType.INT && matchesSemantic(plan, registry, node, semantic, arity, shape);
    }

    static boolean matchesSemantic(OptimizedLogicalPlan plan, OperatorRegistry registry, LogicalNode node,
            SequenceMatchSemantic semantic, int arity, ValueShape shape) {
        if (!(node instanceof OperatorNode)) {
            return false;
        }
        OperatorNode op = (OperatorNode) node;
        return op.inputs().size() == arity
                && op.valueShape() == shape
                && plan.metadata().node(op.nodeId()).cacheEligible()
                && registry.semantic(op.operatorName(), SequenceMatchSemantic.class).orElse(null) == semantic;
    }
}
