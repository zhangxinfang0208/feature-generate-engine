package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.ProjectionMode;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.Optional;

/** 展开独占的默认分隔符拼接及切片，保留共享前缀和显式分隔符边界。 */
public final class SequenceZipRule implements PhysicalRewriteRule {
    @Override public String ruleId() { return "sequence-zip"; }
    @Override public int priority() { return 170; }

    @Override
    public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String id,
            ExecutionEnvironment environment, OperatorRegistry operators) {
        if (environment != ExecutionEnvironment.ONLINE || !(plan.dag().node(id) instanceof OperatorNode root)
                || !isPlainZip(plan, operators, root)) return Optional.empty();

        var projection = new SequenceProjectionSupport(plan, operators, root);
        expandZip(plan, operators, root, projection);
        return projection.rewrite(this, ProjectionMode.ZIP);
    }

    private static boolean isPlainZip(OptimizedLogicalPlan plan, OperatorRegistry operators, OperatorNode node) {
        return node.outputType() == DataType.STRING && node.inputs().size() >= 2
                && SequenceMatchSupport.matchesSemantic(plan, operators, node,
                        ProjectionMode.ZIP.semantic(), node.inputs().size(), ValueShape.SEQUENCE)
                && node.inputs().stream().allMatch(edge ->
                        plan.dag().node(edge.nodeId()).valueShape() == ValueShape.SEQUENCE);
    }

    private static void expandZip(OptimizedLogicalPlan plan, OperatorRegistry operators, OperatorNode zip,
            SequenceProjectionSupport projection) {
        for (var edge : zip.inputs()) {
            var node = plan.dag().node(edge.nodeId());
            if (node instanceof OperatorNode nested && projection.canConsume(nested)
                    && isPlainZip(plan, operators, nested)) {
                expandZip(plan, operators, nested, projection);
                projection.consume(nested);
            } else {
                projection.addColumn(node);
            }
        }
    }
}
