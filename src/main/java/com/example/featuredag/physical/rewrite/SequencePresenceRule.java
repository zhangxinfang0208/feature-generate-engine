package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.logical.LiteralNode;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceMatchMode;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.Optional;

/** C10：将以整数 1 为上限的独占等值计数改写为存在性查询。 */
public final class SequencePresenceRule implements PhysicalRewriteRule {
    @Override public String ruleId() { return "sequence-presence"; }
    @Override public int priority() { return 210; }

    @Override
    public Optional<PhysicalRewrite> match(
            OptimizedLogicalPlan optimized,
            String rootNodeId,
            ExecutionEnvironment environment,
            OperatorRegistry operators) {
        if (environment != ExecutionEnvironment.ONLINE) return Optional.empty();
        LogicalDag dag = optimized.dag();
        LogicalNode root = dag.node(rootNodeId);
        if (!SequenceMatchSupport.matches(optimized, operators, root,
                SequenceMatchSemantic.MINIMUM, 2, ValueShape.SCALAR)) {
            return Optional.empty();
        }
        LogicalNode capNode = dag.node(root.inputs().get(1).nodeId());
        if (!(capNode instanceof LiteralNode)) {
            return Optional.empty();
        }
        LiteralNode cap = (LiteralNode) capNode;
        if (cap.outputType() != DataType.INT || !Integer.valueOf(1).equals(cap.value())) {
            return Optional.empty();
        }
        // C9：其他消费者仍需要完整次数时，由计数规则保留该输出槽。
        LogicalNode length = dag.node(root.inputs().get(0).nodeId());
        if (!SequenceMatchSupport.exclusive(optimized, length)) return Optional.empty();
        return SequenceMatchSupport.matchPositionsForCount(optimized, operators, length)
                .map(positions -> SequenceMatchSupport.rewrite(this, SequenceMatchMode.PRESENCE,
                        positions, Jdk8Compat.listOf(positions.nodeId(), length.nodeId(), rootNodeId)));
    }
}
