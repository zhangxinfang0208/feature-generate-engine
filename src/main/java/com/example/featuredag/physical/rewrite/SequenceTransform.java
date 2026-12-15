package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.IntersectionMode;
import com.example.featuredag.operator.ProjectionMode;
import com.example.featuredag.physical.CachePolicy;
import com.example.featuredag.physical.ExecutionMode;
import com.example.featuredag.physical.ExecutionStage;
import com.example.featuredag.physical.MaterializationPolicy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** 由规划期确定求交方式或逐列读取方式。执行期不需要回看逻辑图。 */
public interface SequenceTransform {
    String EXECUTOR_ID = "sequence-transform";

    String operator();

    final class Intersection implements SequenceTransform {
        private final String operator;
        private final IntersectionMode mode;

        public Intersection(String operator, IntersectionMode mode) {
            this.operator = operator;
            this.mode = Objects.requireNonNull(mode, "mode");
        }

        @Override public String operator() { return operator; }
        public IntersectionMode mode() { return mode; }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Intersection)) return false;
            Intersection that = (Intersection) other;
            return mode == that.mode && Objects.equals(operator, that.operator);
        }

        @Override public int hashCode() { return 31 * Objects.hashCode(operator) + mode.hashCode(); }

        @Override public String toString() {
            return "Intersection[operator=" + operator + ", mode=" + mode + "]";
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
    final class Column {
        private final int input;
        private final String sliceOperator;

        public Column(int input, String sliceOperator) {
            this.input = input;
            this.sliceOperator = sliceOperator;
        }

        public int input() { return input; }
        public String sliceOperator() { return sliceOperator; }
        public boolean sliced() { return sliceOperator != null; }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Column)) return false;
            Column that = (Column) other;
            return input == that.input && Objects.equals(sliceOperator, that.sliceOperator);
        }

        @Override public int hashCode() { return 31 * input + Objects.hashCode(sliceOperator); }

        @Override public String toString() {
            return "Column[input=" + input + ", sliceOperator=" + sliceOperator + "]";
        }
    }

    final class Projection implements SequenceTransform {
        private final String operator;
        private final ProjectionMode mode;
        private final List<Column> columns;

        public Projection(String operator, ProjectionMode mode, List<Column> columns) {
            this.operator = operator;
            this.mode = Objects.requireNonNull(mode, "mode");
            List<Column> snapshot = new ArrayList<>(columns.size());
            for (Column column : columns) snapshot.add(Objects.requireNonNull(column, "column"));
            this.columns = Collections.unmodifiableList(snapshot);
        }

        @Override public String operator() { return operator; }
        public ProjectionMode mode() { return mode; }
        public List<Column> columns() { return columns; }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Projection)) return false;
            Projection that = (Projection) other;
            return mode == that.mode && Objects.equals(operator, that.operator) && columns.equals(that.columns);
        }

        @Override public int hashCode() {
            return 31 * (31 * Objects.hashCode(operator) + mode.hashCode()) + columns.hashCode();
        }

        @Override public String toString() {
            return "Projection[operator=" + operator + ", mode=" + mode + ", columns=" + columns + "]";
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
                MaterializationPolicy.LAZY, true, Collections.<String, Object>singletonMap("transform", this));
    }
}
