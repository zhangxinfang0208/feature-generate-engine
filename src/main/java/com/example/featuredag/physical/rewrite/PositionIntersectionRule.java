package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.IntersectionMode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 长度独占交集时直接计数；其他消费者需要下标时只替换交集内核。 */
public record PositionIntersectionRule(IntersectionMode mode) implements PhysicalRewriteRule {
    public PositionIntersectionRule {
        Objects.requireNonNull(mode, "mode");
    }

    /** @deprecated 请直接指定 {@link IntersectionMode}。 */
    @Deprecated
    public PositionIntersectionRule(boolean countOnly) {
        this(countOnly ? IntersectionMode.COUNT : IntersectionMode.POSITIONS);
    }

    /** @deprecated 使用 {@link #mode()}。 */
    @Deprecated
    public boolean countOnly() { return mode == IntersectionMode.COUNT; }

    @Override public String ruleId() {
        return switch (mode) {
            case COUNT -> "position-intersection-count";
            case POSITIONS -> "position-intersection";
        };
    }

    @Override public int priority() {
        return switch (mode) {
            case COUNT -> 190;
            case POSITIONS -> 180;
        };
    }

    @Override
    public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String id,
            ExecutionEnvironment environment, OperatorRegistry operators) {
        var dag = plan.dag();
        if (environment != ExecutionEnvironment.ONLINE || !(dag.node(id) instanceof OperatorNode root)) {
            return Optional.empty();
        }
        LogicalNode target = root;
        if (mode == IntersectionMode.COUNT) {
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
        var consumed = mode == IntersectionMode.COUNT ? List.of(join.nodeId(), id) : List.of(id);
        return Optional.of(new SequenceTransform.Intersection(join.operatorName(), mode)
                .rewrite(this, root, consumed, inputs));
    }
}
