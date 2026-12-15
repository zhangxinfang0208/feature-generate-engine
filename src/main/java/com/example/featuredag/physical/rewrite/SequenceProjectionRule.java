package com.example.featuredag.physical.rewrite;

import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.ProjectionMode;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.Objects;
import java.util.Optional;

/** @deprecated 旧注册入口，使用 {@link SliceDeltaRule} 或 {@link SequenceZipRule}。 */
@Deprecated
public record SequenceProjectionRule(ProjectionMode mode) implements PhysicalRewriteRule {
    private static final SliceDeltaRule DELTA_RULE = new SliceDeltaRule();
    private static final SequenceZipRule ZIP_RULE = new SequenceZipRule();

    public SequenceProjectionRule {
        Objects.requireNonNull(mode, "mode");
    }

    public SequenceProjectionRule(boolean delta) {
        this(delta ? ProjectionMode.DELTA : ProjectionMode.ZIP);
    }

    public boolean delta() { return mode == ProjectionMode.DELTA; }

    private PhysicalRewriteRule delegate() {
        return switch (mode) {
            case DELTA -> DELTA_RULE;
            case ZIP -> ZIP_RULE;
        };
    }

    @Override public String ruleId() { return delegate().ruleId(); }
    @Override public int priority() { return delegate().priority(); }

    @Override
    public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String id,
            ExecutionEnvironment environment, OperatorRegistry operators) {
        return delegate().match(plan, id, environment, operators);
    }
}
