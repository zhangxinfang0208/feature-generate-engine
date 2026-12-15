package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.logical.LiteralNode;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.ProjectionMode;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 只展开同一执行域内的独占切片和默认分隔符拼接，保留共享前缀和具名特征边界。 */
public record SequenceProjectionRule(ProjectionMode mode) implements PhysicalRewriteRule {
    public SequenceProjectionRule {
        Objects.requireNonNull(mode, "mode");
    }

    /** @deprecated 请直接指定 {@link ProjectionMode}。 */
    @Deprecated
    public SequenceProjectionRule(boolean delta) {
        this(delta ? ProjectionMode.DELTA : ProjectionMode.ZIP);
    }

    /** @deprecated 使用 {@link #mode()}。 */
    @Deprecated
    public boolean delta() { return mode == ProjectionMode.DELTA; }

    @Override public String ruleId() {
        return switch (mode) {
            case DELTA -> "slice-delta";
            case ZIP -> "sequence-zip";
        };
    }
    @Override public int priority() { return 170; }

    @Override
    public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String id,
            ExecutionEnvironment environment, OperatorRegistry operators) {
        if (environment != ExecutionEnvironment.ONLINE
                || !(plan.dag().node(id) instanceof OperatorNode root)) return Optional.empty();
        if (operators.semantic(root.operatorName(), SequenceMatchSemantic.class).orElse(null) != mode.semantic()) {
            return Optional.empty();
        }
        var builder = new ProjectionBuilder(plan, operators, root);
        if (mode == ProjectionMode.DELTA) {
            int arity = root.inputs().size();
            if ((arity != 2 && arity != 3) || root.outputType() != DataType.DOUBLE
                    || !SequenceMatchSupport.matchesSemantic(plan, operators, root,
                            SequenceMatchSemantic.DELTA, arity, ValueShape.SEQUENCE)) return Optional.empty();
            var base = plan.dag().node(root.inputs().get(1).nodeId());
            if (base.valueShape() != ValueShape.SCALAR || !base.outputType().isNumeric()
                    || (arity == 3 && plan.dag().node(root.inputs().get(2).nodeId()).valueShape() != ValueShape.OBJECT)) {
                return Optional.empty();
            }
            builder.addColumn(plan.dag().node(root.inputs().getFirst().nodeId()));
            for (int i = 1; i < arity; i++) builder.addInput(root.inputs().get(i).nodeId());
        } else {
            if (!builder.isPlainZip(root)) return Optional.empty();
            builder.expandZip(root);
        }
        if (builder.consumed.isEmpty()) return Optional.empty();
        builder.consumed.add(id);
        // 同优先级时注册表优先接受覆盖更多节点的外层拼接。
        return Optional.of(new SequenceTransform.Projection(root.operatorName(), mode, builder.columns)
                .rewrite(this, root, builder.consumed, builder.inputs));
    }

    private static final class ProjectionBuilder {
        private final OptimizedLogicalPlan plan;
        private final OperatorRegistry operators;
        private final boolean candidate;
        private final List<String> inputs = new ArrayList<>();
        private final List<String> consumed = new ArrayList<>();
        private final List<SequenceTransform.Column> columns = new ArrayList<>();

        ProjectionBuilder(OptimizedLogicalPlan plan, OperatorRegistry operators, OperatorNode root) {
            this.plan = plan;
            this.operators = operators;
            candidate = root.entityScopes().contains(EntityScope.ITEM);
        }

        boolean isPlainZip(OperatorNode node) {
            return node.outputType() == DataType.STRING && node.inputs().size() >= 2
                    && SequenceMatchSupport.matchesSemantic(plan, operators, node,
                            SequenceMatchSemantic.ZIP, node.inputs().size(), ValueShape.SEQUENCE)
                    && node.inputs().stream().allMatch(edge ->
                            plan.dag().node(edge.nodeId()).valueShape() == ValueShape.SEQUENCE);
        }

        boolean canConsume(LogicalNode node) {
            return node.entityScopes().contains(EntityScope.ITEM) == candidate
                    && SequenceMatchSupport.exclusive(plan, node);
        }

        void expandZip(OperatorNode zip) {
            for (var edge : zip.inputs()) {
                var node = plan.dag().node(edge.nodeId());
                if (node instanceof OperatorNode nested && canConsume(nested) && isPlainZip(nested)) {
                    expandZip(nested);
                    consumed.add(nested.nodeId());
                } else {
                    addColumn(node);
                }
            }
        }

        void addColumn(LogicalNode node) {
            if (node instanceof OperatorNode slice && canConsume(slice)
                    && SequenceMatchSupport.matchesSemantic(plan, operators, slice,
                            SequenceMatchSemantic.SLICE, 2, ValueShape.SEQUENCE)) {
                var values = plan.dag().node(slice.inputs().get(0).nodeId());
                var positions = plan.dag().node(slice.inputs().get(1).nodeId());
                if (values.valueShape() == ValueShape.SEQUENCE && values.outputType() != DataType.EVENT_SEQUENCE
                        && positions.valueShape() == ValueShape.SEQUENCE
                        // 数组字面量声明为 OBJECT，由原切片内核逐项校验下标。
                        && (positions.outputType() == DataType.INT || positions instanceof LiteralNode)) {
                    columns.add(new SequenceTransform.Column(inputs.size(), slice.operatorName()));
                    inputs.add(values.nodeId());
                    inputs.add(positions.nodeId());
                    consumed.add(slice.nodeId());
                    return;
                }
            }
            addInput(node.nodeId());
        }

        void addInput(String id) {
            columns.add(new SequenceTransform.Column(inputs.size(), null));
            inputs.add(id);
        }
    }
}
