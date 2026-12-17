package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.operator.builtin.TimeBucketKernel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** 一个切片及其后顺序执行的逐元素算子。计划只保留绑定的算子和端口，不持有逻辑节点或请求数据。 */
public final class ElementWisePlan implements SequenceTransform {
    private final String slice;
    private final List<Stage> stages;
    private final int inputCount;
    private final TimeBucketKernel timeBucket;

    ElementWisePlan(String slice, List<Stage> stages, int inputCount, TimeBucketKernel timeBucket) {
        this.slice = slice;
        this.stages = Collections.unmodifiableList(new ArrayList<Stage>(stages));
        this.inputCount = inputCount;
        this.timeBucket = timeBucket;
    }

    public int inputCount() { return inputCount; }
    public List<Stage> stages() { return stages; }
    public TimeBucketKernel timeBucket() { return timeBucket; }
    public String operatorAt(int stage) { return stage == 0 ? slice : stages.get(stage - 1).operator.name(); }
    @Override public String operator() { return operatorAt(stages.size()); }
    @Override public String toString() { return (timeBucket == null ? "ElementWise" : "TimeBucket") + stages; }

    /** 结构签名。相同注册表中名字唯一，参数端口与顺序也参与比较，具体参数值由组内物理槽确定。 */
    public static final class Stage {
        private final OperatorDefinition operator;
        private final DataType outputType;
        private final int sequenceArgument;
        private final int arity;
        private final int hash;

        Stage(OperatorDefinition operator, DataType outputType, int sequenceArgument, int arity) {
            this.operator = operator;
            this.outputType = outputType;
            this.sequenceArgument = sequenceArgument;
            this.arity = arity;
            this.hash = Objects.hash(operator.name(), outputType, sequenceArgument, arity);
        }

        public OperatorDefinition operator() { return operator; }
        public int sequenceArgument() { return sequenceArgument; }
        public int arity() { return arity; }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Stage)) return false;
            Stage that = (Stage) other;
            return sequenceArgument == that.sequenceArgument && arity == that.arity
                    && outputType == that.outputType && operator.name().equals(that.operator.name());
        }

        @Override public int hashCode() { return hash; }

        @Override public String toString() {
            return operator.name() + "(seq=" + sequenceArgument + ",arity=" + arity + "," + outputType + ")";
        }
    }
}
