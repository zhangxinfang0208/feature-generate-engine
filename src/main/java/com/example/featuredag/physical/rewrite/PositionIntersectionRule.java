package com.example.featuredag.physical.rewrite;

import com.example.featuredag.operator.IntersectionMode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.Collections;
import java.util.Optional;

/** 保留有序交集下标，供切片、计数等下游共享。 */
public final class PositionIntersectionRule implements PhysicalRewriteRule {
    @Override public String ruleId() { return "position-intersection"; }
    @Override public int priority() { return 180; }

    @Override
    public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String id,
            ExecutionEnvironment environment, OperatorRegistry operators) {
        if (environment != ExecutionEnvironment.ONLINE) return Optional.empty();
        return PositionIntersectionSupport.match(plan, operators, plan.dag().node(id))
                .map(join -> PositionIntersectionSupport.rewrite(this, IntersectionMode.POSITIONS,
                        join, join, Collections.singletonList(id)));
    }
}
