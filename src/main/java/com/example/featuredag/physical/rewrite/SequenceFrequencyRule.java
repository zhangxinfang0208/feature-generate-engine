package com.example.featuredag.physical.rewrite;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceMatchMode;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.Optional;

/** C9：计数节点作为融合根，允许多个下游共享完整的命中次数。 */
public final class SequenceFrequencyRule implements PhysicalRewriteRule {
    @Override public String ruleId() { return "sequence-frequency"; }
    @Override public int priority() { return 200; }

    @Override
    public Optional<PhysicalRewrite> match(
            OptimizedLogicalPlan optimized,
            String rootNodeId,
            ExecutionEnvironment environment,
            OperatorRegistry operators) {
        if (environment != ExecutionEnvironment.ONLINE) return Optional.empty();
        return SequenceMatchSupport.matchPositionsForCount(optimized, operators, optimized.dag().node(rootNodeId))
                .map(positions -> SequenceMatchSupport.rewrite(this, SequenceMatchMode.FREQUENCY,
                        positions, Jdk8Compat.listOf(positions.nodeId(), rootNodeId)));
    }
}
