package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.config.FeatureOutputDescriptor;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.runtime.ExternalValueMaterializer;
import com.example.featuredag.runtime.ValueHandle;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 输出编码器（对外契约适配）：把内部 ValueHandle 物化为外部 List——
 * SEQUENCE 输出原样返回元素 List，其余形状包装为单元素 List；
 * 候选向量输出的每个候选元素单独编码。
 */
final class FeatureOutputEncoder {
    static final class OutputSpec {
        private final ValueShape shape;
        private final Integer sequenceMaxLength;

        OutputSpec(ValueShape shape, Integer sequenceMaxLength) {
            this.shape = shape;
            this.sequenceMaxLength = sequenceMaxLength;
        }

        public ValueShape shape() { return shape; }
        public Integer sequenceMaxLength() { return sequenceMaxLength; }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof OutputSpec)) return false;
            OutputSpec that = (OutputSpec) o;
            return Objects.equals(shape, that.shape)
                    && Objects.equals(sequenceMaxLength, that.sequenceMaxLength);
        }

        @Override
        public int hashCode() {
            return Objects.hash(shape, sequenceMaxLength);
        }

        @Override
        public String toString() {
            return "OutputSpec[shape=" + shape
                    + ", sequenceMaxLength=" + sequenceMaxLength + "]";
        }
    }

    private final Map<String, OutputSpec> outputSpecs;
    private final ExternalValueMaterializer materializer = new ExternalValueMaterializer();

    private FeatureOutputEncoder(Map<String, OutputSpec> outputSpecs) {
        this.outputSpecs = Jdk8Compat.copyOfMap(outputSpecs);
    }

    static FeatureOutputEncoder from(LogicalDag dag) {
        return from(dag, Jdk8Compat.<FeatureOutputDescriptor>listOf());
    }

    static FeatureOutputEncoder from(
            LogicalDag dag,
            List<FeatureOutputDescriptor> outputs) {
        Map<String, Integer> sequenceMaxLengths = new LinkedHashMap<>();
        for (FeatureOutputDescriptor output : outputs) {
            sequenceMaxLengths.put(output.featureName(), output.sequenceMaxLength());
        }
        Map<String, OutputSpec> specs = new LinkedHashMap<>();
        // 输出形状取自逻辑推断最终结果，而非原始配置声明，确保编码契约与实际节点一致（C6）。
        dag.featureOutputNodeIds().keySet().forEach(featureName -> {
            ValueShape shape = dag.featureOutput(featureName).valueShape();
            Integer sequenceMaxLength = sequenceMaxLengths.get(featureName);
            if (sequenceMaxLength != null
                    && sequenceMaxLength > 1
                    && shape != ValueShape.SEQUENCE) {
                throw new IllegalArgumentException(
                        "seq_max_length for non-sequence feature " + featureName
                                + " must be 1, got: " + sequenceMaxLength);
            }
            specs.put(
                    featureName,
                    new OutputSpec(
                            shape,
                            sequenceMaxLength));
        });
        return new FeatureOutputEncoder(specs);
    }

    List<?> encode(String featureName, ValueHandle handle) {
        return encodeValue(featureName, Objects.requireNonNull(handle, "handle"));
    }

    List<?> encode(String featureName, ValueHandle handle, OutputSpec spec) {
        return encodeValue(featureName, Objects.requireNonNull(handle, "handle"), spec);
    }

    List<?> encodeCandidateElement(String featureName, Object value) {
        return encodeBatchElement(featureName, value);
    }

    List<?> encodeBatchElement(String featureName, Object value) {
        return encodeValue(featureName, value);
    }

    private List<?> encodeValue(String featureName, Object rawValue) {
        return encodeValue(featureName, rawValue, requireSpec(featureName));
    }

    OutputSpec requireSpec(String featureName) {
        OutputSpec spec = outputSpecs.get(featureName);
        if (spec == null) {
            throw new NullPointerException("Unknown output feature: " + featureName);
        }
        return spec;
    }

    // C6：同一输出特征的配置在候选/批次循环外解析一次，循环内直接复用。
    List<?> encodeValue(String featureName, Object rawValue, OutputSpec spec) {
        // C6：长度规范化只发生于最终输出；物化器不遍历将被丢弃的序列后缀。
        Object value = spec.shape() == ValueShape.SEQUENCE && spec.sequenceMaxLength() != null
                ? materializer.materializeRaw(rawValue, spec.sequenceMaxLength())
                : materializer.materializeRaw(rawValue);
        // 公共 API 始终返回 List：序列展开为元素列表，标量/对象包装为单元素列表。
        if (spec.shape() == ValueShape.SEQUENCE) {
            if (!(value instanceof List<?>)) {
                throw new IllegalStateException(
                        "Sequence output did not materialize as List: " + featureName);
            }
            return (List<?>) value;
        }
        return FeatureValueCollections.singleton(value);
    }

    // C6：序列仅截断、不补齐；标量直接物化，省去单元素包装。
    Object encodeColumnCell(String featureName, Object value, OutputSpec spec) {
        return spec.shape() == ValueShape.SEQUENCE
                ? encodeValue(featureName, value, spec)
                : materializer.materializeRaw(value);
    }
}
