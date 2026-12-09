package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.BatchOperatorResultBuilder;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.RecoverableBatchOperatorKernel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 逐位置拼接两个或更多等长序列，可用末尾对象字面量覆盖分隔符。 */
public final class ZipConcatOperator extends AbstractBuiltinOperator
        implements RecoverableBatchOperatorKernel {
    public ZipConcatOperator() {
        super("zip_concat", 2, Integer.MAX_VALUE, true, true);
    }

    @Override
    public OperatorInference infer(List<OperatorInputMetadata> inputs) {
        // 事件元素无既定字符串契约：构图期即拒绝 EVENT_SEQUENCE，运行时元素检查为防御。
        for (OperatorInputMetadata input : inputs) {
            if (input.outputType() == DataType.EVENT_SEQUENCE) {
                throw new IllegalArgumentException(
                        "zip_concat does not support event sequence elements");
            }
        }
        return OperatorSupport.fixedInference(inputs, DataType.STRING, ValueShape.SEQUENCE);
    }

    @Override
    public Object evaluate(List<Object> arguments) {
        int sequenceCount = arguments.size();
        String delimiter = "#";
        Object last = arguments.get(arguments.size() - 1);
        // 最后一个参数只有在 OBJECT/Map 时才解释为配置；否则它仍是一条待拼接序列。
        if (last instanceof Map<?, ?>) {
            sequenceCount--;
            Map<?, ?> config = (Map<?, ?>) last;
            Object configured = config.get("delimiter");
            if (configured != null) delimiter = String.valueOf(configured);
        }
        if (sequenceCount < 2) {
            throw new IllegalArgumentException("zip_concat requires at least two sequences");
        }
        return zipSequences(arguments, sequenceCount, delimiter);
    }

    @Override
    public BatchOperatorResult evaluateBatch(BatchOperatorCall call) {
        BatchOperatorResultBuilder result = new BatchOperatorResultBuilder(call.rowCount());
        // 同组、同序列身份、同分隔符的组合只拼接一次，随后按 Batch 原行序复用结果。
        Map<ZipBatchKey, Object> values = new LinkedHashMap<ZipBatchKey, Object>();
        for (int rowIndex = 0; rowIndex < call.rowCount(); rowIndex++) {
            Object[] rowArguments = new Object[call.arguments().size()];
            for (int index = 0; index < rowArguments.length; index++) {
                rowArguments[index] = call.arguments().get(index).valueAt(rowIndex);
            }
            int groupIndex = call.layout().groupIndexAt(rowIndex);
            try {
                int sequenceCount = rowArguments.length;
                Object last = rowArguments[sequenceCount - 1];
                String delimiter = "#";
                if (last instanceof Map<?, ?>) {
                    sequenceCount--;
                    Object configured = ((Map<?, ?>) last).get("delimiter");
                    if (configured != null) delimiter = String.valueOf(configured);
                }
                if (sequenceCount < 2) {
                    throw new IllegalArgumentException(
                            "zip_concat requires at least two sequences");
                }
                // key 只比较序列前缀；行数组由 key 独占，配置只保留解析后的 delimiter。
                if (sequenceCount < rowArguments.length) rowArguments[sequenceCount] = null;
                ZipBatchKey key = new ZipBatchKey(groupIndex, rowArguments, sequenceCount, delimiter);
                Object value = values.get(key);
                if (value == null) {
                    value = zipSequences(Arrays.asList(rowArguments), sequenceCount, delimiter);
                    values.put(key, value);
                }
                result.addValue(value);
            } catch (RuntimeException error) {
                result.addFailure(error);
            }
        }
        return result.build();
    }

    private List<String> zipSequences(
            List<Object> arguments,
            int sequenceCount,
            String delimiter) {
        int size = -1;
        // 先统一验证所有序列等长，再进入按行拼接，避免生成一半结果后才发现形状错误。
        for (int index = 0; index < sequenceCount; index++) {
            Object sequence = arguments.get(index);
            int sequenceSize;
            if (sequence instanceof OperatorSequence) {
                sequenceSize = ((OperatorSequence) sequence).size();
            } else if (sequence instanceof List<?>) {
                sequenceSize = ((List<?>) sequence).size();
            } else {
                throw new IllegalArgumentException(name() + " expects a sequence for sequence "
                        + index + ", got: " + OperatorSupport.typeName(sequence));
            }
            if (size < 0) size = sequenceSize;
            if (sequenceSize != size) {
                throw new IllegalArgumentException(
                        "zip_concat requires sequences of equal length; sequence " + index
                                + " has length " + sequenceSize + ", expected " + size);
            }
        }
        if (size == 0) return Collections.emptyList();
        List<String> result = new ArrayList<String>(size);
        for (int row = 0; row < size; row++) {
            if (sequenceCount == 2) {
                // 双列是嵌套 zip 的常见形态，直接一次生成最终字符串。
                String left = elementText(arguments, 0, row);
                result.add(left + delimiter + elementText(arguments, 1, row));
            } else {
                StringBuilder joined = new StringBuilder();
                joined.append(elementText(arguments, 0, row));
                for (int column = 1; column < sequenceCount; column++) {
                    joined.append(delimiter).append(elementText(arguments, column, row));
                }
                result.add(joined.toString());
            }
        }
        return Collections.unmodifiableList(result);
    }

    private String elementText(List<Object> arguments, int column, int row) {
        Object element = OperatorSupport.sequenceElementAt(arguments.get(column), row, name(), "sequence");
        if (element instanceof Map<?, ?>) {
            throw new IllegalArgumentException(
                    "zip_concat does not support event sequence elements"
                            + " (column " + column + ", row " + row + ")");
        }
        return String.valueOf(element);
    }

    private static final class ZipBatchKey {
        private final int groupIndex;
        private final Object[] sequences;
        private final int sequenceCount;
        private final String delimiter;
        private final int hashCode;

        private ZipBatchKey(int groupIndex, Object[] sequences, int sequenceCount, String delimiter) {
            this.groupIndex = groupIndex;
            // 序列用身份比较，既避免深比较成本，也使不同 SequenceView 的选择语义保持隔离；
            // 数组按引用持有，调用方保证是本行刚构建、后续不再持有可变引用的独占数组。
            this.sequences = sequences;
            this.sequenceCount = sequenceCount;
            this.delimiter = delimiter;
            int hash = 31 * groupIndex + delimiter.hashCode();
            for (int i = 0; i < sequenceCount; i++) {
                hash = 31 * hash + System.identityHashCode(sequences[i]);
            }
            this.hashCode = hash;
        }

        @Override
        public boolean equals(Object value) {
            if (this == value) return true;
            if (!(value instanceof ZipBatchKey)) return false;
            ZipBatchKey other = (ZipBatchKey) value;
            if (groupIndex != other.groupIndex
                    || !delimiter.equals(other.delimiter)
                    || sequenceCount != other.sequenceCount) {
                return false;
            }
            for (int index = 0; index < sequenceCount; index++) {
                if (sequences[index] != other.sequences[index]) return false;
            }
            return true;
        }

        @Override
        public int hashCode() {
            return hashCode;
        }
    }
}
