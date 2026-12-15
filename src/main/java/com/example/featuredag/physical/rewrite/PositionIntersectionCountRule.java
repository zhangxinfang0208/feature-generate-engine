package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.IntersectionMode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.Arrays;
import java.util.Optional;

/** 仅当长度节点独占交集时直接计数，保留两路下标生产者。 */
public final class PositionIntersectionCountRule implements PhysicalRewriteRule {
    @Override public String ruleId() { return "position-intersection-count"; }
    @Override public int priority() { return 190; }

    @Override
    public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String id,
            ExecutionEnvironment environment, OperatorRegistry operators) {
        if (environment != ExecutionEnvironment.ONLINE) return Optional.empty();
        LogicalNode root = plan.dag().node(id);
        if (!SequenceMatchSupport.matches(plan, operators, root,
                SequenceMatchSemantic.LENGTH, 1, ValueShape.SCALAR)) return Optional.empty();

        OperatorNode length = (OperatorNode) root;
        LogicalNode target = plan.dag().node(length.inputs().get(0).nodeId());
        if (!SequenceMatchSupport.exclusive(plan, target)) return Optional.empty();
        return PositionIntersectionSupport.match(plan, operators, target)
                .map(join -> PositionIntersectionSupport.rewrite(this, IntersectionMode.COUNT,
                        length, join, Arrays.asList(join.nodeId(), id)));
    }
}
