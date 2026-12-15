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
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 每次匹配独立收集列和外部输入。只消费同一执行域内独占的切片和中间节点。 */
final class SequenceProjectionSupport {
    private final OperatorNode root;
    private final OptimizedLogicalPlan plan;
    private final OperatorRegistry operators;
    private final boolean candidate;
    private final List<String> inputs = new ArrayList<>();
    private final List<String> consumed = new ArrayList<>();
    private final List<SequenceTransform.Column> columns = new ArrayList<>();

    SequenceProjectionSupport(OptimizedLogicalPlan plan, OperatorRegistry operators, OperatorNode root) {
        this.root = root;
        this.plan = plan;
        this.operators = operators;
        candidate = root.entityScopes().contains(EntityScope.ITEM);
    }

    boolean canConsume(LogicalNode node) {
        return node.entityScopes().contains(EntityScope.ITEM) == candidate
                && SequenceMatchSupport.exclusive(plan, node);
    }

    void consume(OperatorNode node) {
        consumed.add(node.nodeId());
    }

    void addColumn(LogicalNode node) {
        if (node instanceof OperatorNode && canConsume(node)
                && SequenceMatchSupport.matchesSemantic(plan, operators, node,
                        SequenceMatchSemantic.SLICE, 2, ValueShape.SEQUENCE)) {
            OperatorNode slice = (OperatorNode) node;
            LogicalNode values = plan.dag().node(slice.inputs().get(0).nodeId());
            LogicalNode positions = plan.dag().node(slice.inputs().get(1).nodeId());
            if (values.valueShape() == ValueShape.SEQUENCE && values.outputType() != DataType.EVENT_SEQUENCE
                    && positions.valueShape() == ValueShape.SEQUENCE
                    // 数组字面量声明为 OBJECT，由原切片内核逐项校验下标。
                    && (positions.outputType() == DataType.INT || positions instanceof LiteralNode)) {
                columns.add(new SequenceTransform.Column(inputs.size(), slice.operatorName()));
                inputs.add(values.nodeId());
                inputs.add(positions.nodeId());
                consume(slice);
                return;
            }
        }
        addInput(node.nodeId());
    }

    void addInput(String id) {
        columns.add(new SequenceTransform.Column(inputs.size(), null));
        inputs.add(id);
    }

    Optional<PhysicalRewrite> rewrite(PhysicalRewriteRule rule, ProjectionMode mode) {
        if (consumed.isEmpty()) return Optional.empty();
        consume(root);
        // 同优先级时优先采用覆盖更多节点的改写。
        return Optional.of(new SequenceTransform.Projection(root.operatorName(), mode, columns)
                .rewrite(rule, root, consumed, inputs));
    }
}
