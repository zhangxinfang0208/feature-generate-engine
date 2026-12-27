package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.physical.CachePolicy;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.ExecutionMode;
import com.example.featuredag.physical.ExecutionStage;
import com.example.featuredag.physical.MaterializationPolicy;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.Optional;

/** C8/C9：仅消费直接相连且独占的下标和切片，保留具名特征的默认值边界。 */
public final class SequenceFirstMatchRule implements PhysicalRewriteRule {
    public static final String EXECUTOR_ID = "sequence-first-match";

    @Override public String ruleId() { return "sequence-first-match"; }
    @Override public int priority() { return 230; }

    @Override
    public Optional<PhysicalRewrite> match(OptimizedLogicalPlan optimized, String rootNodeId,
            ExecutionEnvironment environment, OperatorRegistry operators) {
        if (environment != ExecutionEnvironment.ONLINE) return Optional.empty();
        LogicalDag dag = optimized.dag();
        LogicalNode rootNode = dag.node(rootNodeId);
        if (!(rootNode instanceof OperatorNode)) return Optional.empty();
        OperatorNode first = (OperatorNode) rootNode;
        if (!SequenceMatchSupport.matchesSemantic(optimized, operators, first,
                SequenceMatchSemantic.FIRST, 1, ValueShape.SCALAR)) return Optional.empty();
        LogicalNode sliceNode = dag.node(Jdk8Compat.first(first.inputs()).nodeId());
        if (!(sliceNode instanceof OperatorNode)) return Optional.empty();
        OperatorNode slice = (OperatorNode) sliceNode;
        if (!SequenceMatchSupport.matchesSemantic(optimized, operators, slice,
                SequenceMatchSemantic.SLICE, 2, ValueShape.SEQUENCE)
                || !SequenceMatchSupport.exclusive(optimized, slice)) return Optional.empty();

        LogicalNode values = dag.node(Jdk8Compat.first(slice.inputs()).nodeId());
        DataType type = values.outputType();
        if (!SequenceMatchSupport.isSource(dag, values, ValueShape.SEQUENCE)
                || values.entityScopes().contains(EntityScope.ITEM)
                || !(type.isNumeric() || type == DataType.STRING || type == DataType.BOOLEAN)
                || slice.outputType() != type || first.outputType() != type) return Optional.empty();

        return SequenceMatchSupport.matchPositions(optimized, operators, dag.node(slice.inputs().get(1).nodeId()))
                .map(pos -> new PhysicalRewrite(ruleId(), priority(), 1L, rootNodeId,
                        Jdk8Compat.listOf(pos.nodeId(), slice.nodeId(), rootNodeId),
                        Jdk8Compat.listOf(values.nodeId(), pos.inputs().get(0).nodeId(), pos.inputs().get(1).nodeId()),
                        EXECUTOR_ID, ExecutionStage.CANDIDATE_BATCH, ExecutionMode.BATCH,
                        CachePolicy.NONE, MaterializationPolicy.LAZY, true,
                        Jdk8Compat.<String, Object>mapOf(
                                "positionsOperator", pos.operatorName(),
                                "sliceOperator", slice.operatorName(),
                                "firstOperator", first.operatorName())));
    }
}
