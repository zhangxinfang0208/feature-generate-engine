package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.IntersectionMode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.List;
import java.util.Optional;

/** 两种求交规则共用的有序性校验和输入槽绑定。 */
final class PositionIntersectionSupport {
    private PositionIntersectionSupport() {}

    static Optional<OperatorNode> match(OptimizedLogicalPlan plan, OperatorRegistry operators, LogicalNode target) {
        if (!(target instanceof OperatorNode join) || !SequenceMatchSupport.matches(plan, operators,
                join, SequenceMatchSemantic.INTERSECTION, 2, ValueShape.SEQUENCE)) return Optional.empty();

        // 普通 INT 序列不保证有序。只接受两个直接的 POSITIONS 结果，不穿透具名特征默认值。
        var dag = plan.dag();
        for (var edge : join.inputs()) {
            var positions = dag.node(edge.nodeId());
            if (!SequenceMatchSupport.matches(plan, operators, positions,
                    SequenceMatchSemantic.POSITIONS, 2, ValueShape.SEQUENCE)
                    || dag.node(positions.inputs().get(0).nodeId()).valueShape() != ValueShape.SEQUENCE
                    || dag.node(positions.inputs().get(1).nodeId()).valueShape() != ValueShape.SCALAR) {
                return Optional.empty();
            }
        }
        return Optional.of(join);
    }

    static PhysicalRewrite rewrite(PhysicalRewriteRule rule, IntersectionMode mode,
            OperatorNode root, OperatorNode join, List<String> consumed) {
        var inputs = join.inputs().stream().map(edge -> edge.nodeId()).toList();
        return new SequenceTransform.Intersection(join.operatorName(), mode).rewrite(rule, root, consumed, inputs);
    }
}
