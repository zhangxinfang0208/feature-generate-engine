package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.IntersectionMode;
import com.example.featuredag.operator.builtin.TimeBucketKernel;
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

    final class TimeBucket implements SequenceTransform {
        private final TimeBucketKernel kernel;
        private final List<String> operators;

        TimeBucket(TimeBucketKernel kernel, OperatorNode... stages) {
            this.kernel = kernel;
            List<String> names = new ArrayList<String>();
            for (OperatorNode stage : stages) names.add(stage.operatorName());
            this.operators = Collections.unmodifiableList(names);
        }
        public TimeBucketKernel kernel() { return kernel; }
        public String stage(int index) { return operators.get(index); }
        @Override public String operator() { return operators.get(operators.size() - 1); }
        @Override public String toString() { return "TimeBucket" + operators; }
    }

    final class GroupZip implements SequenceTransform {
        private final String group;
        private final String zip;
        GroupZip(String group, String zip) { this.group = group; this.zip = zip; }
        public String zip() { return zip; }
        @Override public String operator() { return group; }
        @Override public String toString() { return "GroupZip[" + group + ", " + zip + "]"; }
    }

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
