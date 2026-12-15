package com.example.featuredag.physical.rewrite;

import com.example.featuredag.operator.IntersectionMode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 保留有序交集下标，供切片、计数等下游共享。 */
public record PositionIntersectionRule(IntersectionMode mode) implements PhysicalRewriteRule {
    // 仅供旧构造器转发计数请求。标准清单直接注册独立的计数规则。
    private static final PositionIntersectionCountRule LEGACY_COUNT = new PositionIntersectionCountRule();

    public PositionIntersectionRule() {
        this(IntersectionMode.POSITIONS);
    }

    /** @deprecated 取下标用无参构造器，计数用 {@link PositionIntersectionCountRule}。 */
    @Deprecated
    public PositionIntersectionRule {
        Objects.requireNonNull(mode, "mode");
    }

    /** @deprecated 取下标用无参构造器，计数用 {@link PositionIntersectionCountRule}。 */
    @Deprecated
    public PositionIntersectionRule(boolean countOnly) {
        this(countOnly ? IntersectionMode.COUNT : IntersectionMode.POSITIONS);
    }

    /** @deprecated 使用 {@link #mode()}。 */
    @Deprecated
    public boolean countOnly() { return mode == IntersectionMode.COUNT; }

    @Override public String ruleId() {
        return mode == IntersectionMode.COUNT ? LEGACY_COUNT.ruleId() : "position-intersection";
    }

    @Override public int priority() {
        return mode == IntersectionMode.COUNT ? LEGACY_COUNT.priority() : 180;
    }

    @Override
    public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String id,
            ExecutionEnvironment environment, OperatorRegistry operators) {
        if (mode == IntersectionMode.COUNT) return LEGACY_COUNT.match(plan, id, environment, operators);
        if (environment != ExecutionEnvironment.ONLINE) return Optional.empty();
        return PositionIntersectionSupport.match(plan, operators, plan.dag().node(id))
                .map(join -> PositionIntersectionSupport.rewrite(this, IntersectionMode.POSITIONS,
                        join, join, List.of(id)));
    }
}
