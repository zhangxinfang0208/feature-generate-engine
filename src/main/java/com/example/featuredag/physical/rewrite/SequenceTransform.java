package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.IntersectionMode;
import com.example.featuredag.operator.ProjectionMode;
import com.example.featuredag.physical.CachePolicy;
import com.example.featuredag.physical.ExecutionMode;
import com.example.featuredag.physical.ExecutionStage;
import com.example.featuredag.physical.MaterializationPolicy;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 由规划期确定求交方式或逐列读取方式。执行期不需要回看逻辑图。 */
public sealed interface SequenceTransform {
    String EXECUTOR_ID = "sequence-transform";

    String operator();

    record Intersection(String operator, IntersectionMode mode) implements SequenceTransform {
        public Intersection {
            Objects.requireNonNull(mode, "mode");
        }

        /** @deprecated 请直接指定 {@link IntersectionMode}。 */
        @Deprecated
        public Intersection(String operator, boolean countOnly) {
            this(operator, countOnly ? IntersectionMode.COUNT : IntersectionMode.POSITIONS);
        }

        /** @deprecated 使用 {@link #mode()}。 */
        @Deprecated
        public boolean countOnly() { return mode == IntersectionMode.COUNT; }
    }

    /** 切片列占用两个相邻输入槽（原序列、下标），普通列只占一个槽。 */
    record Column(int input, String sliceOperator) {
        public boolean sliced() { return sliceOperator != null; }
    }

    record Projection(String operator, ProjectionMode mode, List<Column> columns) implements SequenceTransform {
        public Projection {
            Objects.requireNonNull(mode, "mode");
            columns = List.copyOf(columns);
        }

        /** @deprecated 请直接指定 {@link ProjectionMode}。 */
        @Deprecated
        public Projection(String operator, boolean delta, List<Column> columns) {
            this(operator, delta ? ProjectionMode.DELTA : ProjectionMode.ZIP, columns);
        }

        /** @deprecated 使用 {@link #mode()}。 */
        @Deprecated
        public boolean delta() { return mode == ProjectionMode.DELTA; }
    }

    default PhysicalRewrite rewrite(PhysicalRewriteRule rule, OperatorNode root,
            List<String> consumed, List<String> inputs) {
        boolean candidate = root.entityScopes().contains(EntityScope.ITEM);
        return new PhysicalRewrite(rule.ruleId(), rule.priority(), consumed.size(), root.nodeId(),
                consumed, inputs, EXECUTOR_ID,
                candidate ? ExecutionStage.CANDIDATE_BATCH : ExecutionStage.REQUEST_SHARED,
                candidate ? ExecutionMode.BATCH : ExecutionMode.REQUEST,
                candidate ? CachePolicy.NONE : CachePolicy.REQUEST,
                MaterializationPolicy.LAZY, true, Map.of("transform", this));
    }
}
