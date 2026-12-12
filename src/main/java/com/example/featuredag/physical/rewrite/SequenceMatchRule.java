package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.logical.FeatureOutputNode;
import com.example.featuredag.logical.LiteralNode;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.logical.SourceNode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.physical.CachePolicy;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.ExecutionMode;
import com.example.featuredag.physical.ExecutionStage;
import com.example.featuredag.physical.MaterializationPolicy;
import com.example.featuredag.physical.PhysicalExecutorIds;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** C8/C10：按语义和引用关系选择等值频次或存在性索引，计划中保留所有特征边界。 */
public final class SequenceMatchRule implements PhysicalRewriteRule {
    private final boolean presenceOnly;

    public SequenceMatchRule(boolean presenceOnly) {
        this.presenceOnly = presenceOnly;
    }

    @Override public String ruleId() { return presenceOnly ? "sequence-presence" : "sequence-frequency"; }
    @Override public int priority() { return presenceOnly ? 210 : 200; }

    @Override
    public Optional<PhysicalRewrite> match(
            OptimizedLogicalPlan optimized,
            String rootNodeId,
            ExecutionEnvironment environment,
            OperatorRegistry operators) {
        if (environment != ExecutionEnvironment.ONLINE) return Optional.empty();
        LogicalDag dag = optimized.dag();
        LogicalNode root = dag.node(rootNodeId);
        LogicalNode length = root;
        if (presenceOnly) {
            if (!matches(optimized, operators, root, SequenceMatchSemantic.MINIMUM, 2, ValueShape.SCALAR)
                    || !(dag.node(root.inputs().get(1).nodeId()) instanceof LiteralNode cap)
                    || cap.outputType() != DataType.INT || !Integer.valueOf(1).equals(cap.value())) {
                return Optional.empty();
            }
            length = dag.node(root.inputs().get(0).nodeId());
            if (!exclusive(optimized, length)) return Optional.empty();
        }
        if (!matches(optimized, operators, length, SequenceMatchSemantic.LENGTH, 1, ValueShape.SCALAR)) {
            return Optional.empty();
        }
        LogicalNode pos = dag.node(length.inputs().get(0).nodeId());
        if (!(pos instanceof OperatorNode positions) || !exclusive(optimized, pos)
                || !matches(optimized, operators, pos, SequenceMatchSemantic.POSITIONS, 2, ValueShape.SEQUENCE)) {
            return Optional.empty();
        }
        LogicalNode seq = dag.node(pos.inputs().get(0).nodeId());
        LogicalNode key = dag.node(pos.inputs().get(1).nodeId());
        if (!isStringSource(dag, seq, ValueShape.SEQUENCE) || seq.entityScopes().contains(EntityScope.ITEM)
                || !isStringSource(dag, key, ValueShape.SCALAR) || !key.entityScopes().contains(EntityScope.ITEM)) {
            return Optional.empty();
        }
        // C9：共享计数只能作为融合根，位置序列或内部计数被复用时不得吞掉。
        List<String> consumed = presenceOnly
                ? List.of(pos.nodeId(), length.nodeId(), rootNodeId)
                : List.of(pos.nodeId(), rootNodeId);
        return Optional.of(new PhysicalRewrite(ruleId(), priority(), 1L, rootNodeId,
                consumed, List.of(seq.nodeId(), key.nodeId()), PhysicalExecutorIds.SEQUENCE_MATCH,
                ExecutionStage.CANDIDATE_BATCH, ExecutionMode.BATCH, CachePolicy.NONE,
                MaterializationPolicy.LAZY, true,
                Map.of("presenceOnly", presenceOnly, "sourceOperator", positions.operatorName())));
    }

    private static boolean isStringSource(LogicalDag dag, LogicalNode input, ValueShape shape) {
        return input instanceof FeatureOutputNode output
                && dag.node(output.producerNodeId()) instanceof SourceNode
                && input.outputType() == DataType.STRING && input.valueShape() == shape;
    }

    private static boolean exclusive(OptimizedLogicalPlan plan, LogicalNode node) {
        return !plan.dag().rootNodeIds().contains(node.nodeId())
                && plan.metadata().node(node.nodeId()).referenceCount() == 1;
    }

    private static boolean matches(OptimizedLogicalPlan plan, OperatorRegistry registry, LogicalNode node,
            SequenceMatchSemantic semantic, int arity, ValueShape shape) {
        return node instanceof OperatorNode op && op.inputs().size() == arity
                && op.valueShape() == shape && op.outputType() == DataType.INT
                && plan.metadata().node(op.nodeId()).cacheEligible()
                && registry.semantic(op.operatorName(), SequenceMatchSemantic.class).orElse(null) == semantic;
    }
}
