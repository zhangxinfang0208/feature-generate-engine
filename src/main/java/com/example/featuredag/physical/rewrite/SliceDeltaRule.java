package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.ProjectionMode;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.Optional;

/** 将独占切片并入时间差计算，基准值和可选配置仍按原顺序传入。 */
public final class SliceDeltaRule implements PhysicalRewriteRule {
    @Override public String ruleId() { return "slice-delta"; }
    @Override public int priority() { return 170; }

    @Override
    public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String id,
            ExecutionEnvironment environment, OperatorRegistry operators) {
        if (environment != ExecutionEnvironment.ONLINE
                || !(plan.dag().node(id) instanceof OperatorNode root)) return Optional.empty();
        var inputs = root.inputs();
        int arity = inputs.size();
        if ((arity != 2 && arity != 3) || root.outputType() != DataType.DOUBLE
                || !SequenceMatchSupport.matchesSemantic(plan, operators, root,
                        ProjectionMode.DELTA.semantic(), arity, ValueShape.SEQUENCE)) return Optional.empty();
        var base = plan.dag().node(inputs.get(1).nodeId());
        if (base.valueShape() != ValueShape.SCALAR || !base.outputType().isNumeric()
                || (arity == 3 && plan.dag().node(inputs.get(2).nodeId()).valueShape() != ValueShape.OBJECT)) {
            return Optional.empty();
        }

        var projection = new SequenceProjectionSupport(plan, operators, root);
        projection.addColumn(plan.dag().node(inputs.getFirst().nodeId()));
        for (int i = 1; i < arity; i++) projection.addInput(inputs.get(i).nodeId());
        return projection.rewrite(this, ProjectionMode.DELTA);
    }
}
