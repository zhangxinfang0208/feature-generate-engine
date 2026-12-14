package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.List;
import java.util.Optional;

/** 长度独占交集时直接计数；其他消费者需要下标时只替换交集内核。 */
public record PositionIntersectionRule(boolean countOnly) implements PhysicalRewriteRule {
    @Override public String ruleId() {
        return countOnly ? "position-intersection-count" : "position-intersection";
    }

    @Override public int priority() { return countOnly ? 190 : 180; }

    @Override
    public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String id,
            ExecutionEnvironment environment, OperatorRegistry operators) {
        var dag = plan.dag();
        if (environment != ExecutionEnvironment.ONLINE || !(dag.node(id) instanceof OperatorNode root)) {
            return Optional.empty();
        }
        LogicalNode target = root;
        if (countOnly) {
            if (!SequenceMatchSupport.matches(plan, operators, root,
                    SequenceMatchSemantic.LENGTH, 1, ValueShape.SCALAR)) return Optional.empty();
            target = dag.node(root.inputs().getFirst().nodeId());
            if (!SequenceMatchSupport.exclusive(plan, target)) return Optional.empty();
        }
        if (!(target instanceof OperatorNode join) || !SequenceMatchSupport.matches(plan, operators,
                join, SequenceMatchSemantic.INTERSECTION, 2, ValueShape.SEQUENCE)) return Optional.empty();

        // INT 序列本身不保证有序。只接受两个直接的 POSITIONS 结果，不穿透具名特征默认值。
        for (var edge : join.inputs()) {
            var positions = dag.node(edge.nodeId());
            if (!SequenceMatchSupport.matches(plan, operators, positions,
                    SequenceMatchSemantic.POSITIONS, 2, ValueShape.SEQUENCE)
                    || dag.node(positions.inputs().get(0).nodeId()).valueShape() != ValueShape.SEQUENCE
                    || dag.node(positions.inputs().get(1).nodeId()).valueShape() != ValueShape.SCALAR) {
                return Optional.empty();
            }
        }
        var inputs = join.inputs().stream().map(edge -> edge.nodeId()).toList();
        var consumed = countOnly ? List.of(join.nodeId(), id) : List.of(id);
        return Optional.of(new SequenceTransform.Intersection(join.operatorName(), countOnly)
                .rewrite(this, root, consumed, inputs));
    }
}
