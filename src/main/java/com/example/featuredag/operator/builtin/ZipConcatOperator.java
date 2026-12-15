package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.operator.OperatorSemantic;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.BatchOperatorResultBuilder;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.RecoverableBatchOperatorKernel;

import java.util.AbstractList;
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
        super("zip_concat", 2, Integer.MAX_VALUE, true, true,
                Collections.<OperatorSemantic>singletonList(SequenceMatchSemantic.ZIP));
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
        if (sequenceCount == 2) {
            Object left = arguments.get(0);
            Object right = arguments.get(1);
            if (left instanceof List<?> && right instanceof List<?>
                    && !(left instanceof OperatorSequence) && !(right instanceof OperatorSequence)) {
                return zipPair((List<?>) left, (List<?>) right, delimiter);
            }
        }
        List<?>[] columns = new List<?>[sequenceCount];
        int size = -1;
        for (int index = 0; index < sequenceCount; index++) {
            Object sequence = arguments.get(index);
            if (sequence instanceof OperatorSequence) {
                // 视图优先于 List，与 sequenceElementAt 的读取顺序一致。
                final OperatorSequence view = (OperatorSequence) sequence;
                columns[index] = new AbstractList<Object>() {
                    @Override public int size() { return view.size(); }
                    @Override public Object get(int row) { return view.elementAt(row); }
                };
            } else if (sequence instanceof List<?>) {
                columns[index] = (List<?>) sequence;
            } else {
                throw new IllegalArgumentException(name() + " expects a sequence for sequence "
                        + index + ", got: " + OperatorSupport.typeName(sequence));
            }
            int length = columns[index].size();
            if (index == 0) size = length;
            if (length != size) {
                throw new IllegalArgumentException(
                        "zip_concat requires sequences of equal length; sequence " + index
                                + " has length " + length + ", expected " + size);
            }
        }
        if (size == 0) return Collections.emptyList();
        List<String> result = new ArrayList<String>(size);
        // 数值文本和分隔符合计估容；大列数或长分隔符不应触发过大的首次数组分配。
        long estimatedLength = 20L * sequenceCount + (long) (sequenceCount - 1) * delimiter.length();
        StringBuilder joined = new StringBuilder((int) Math.min(256L, estimatedLength));
        for (int row = 0; row < size; row++) {
            joined.setLength(0);
            for (int column = 0; column < columns.length; column++) {
                if (column > 0) joined.append(delimiter);
                Object value = columns[column].get(row);
                // 短宽 Double 序列实测走 JDK 的 toString 格式化后再追加更省时。
                if (value instanceof Double) joined.append(value.toString());
                else if (value instanceof Long) joined.append(((Long) value).longValue());
                else if (value instanceof Integer) joined.append(((Integer) value).intValue());
                else if (value instanceof Float) joined.append(value.toString());
                else if (value instanceof Map<?, ?>) {
                    throw eventElement(column, row);
                } else joined.append(value);
            }
            result.add(joined.toString());
        }
        return Collections.unmodifiableList(result);
    }

    // 两列是嵌套 zip 的常用形态，固定参数拼接可跳过列数组、内层循环及缓冲区拷贝。
    private List<String> zipPair(List<?> left, List<?> right, String delimiter) {
        int size = left.size();
        int rightSize = right.size();
        if (size != rightSize) {
            throw new IllegalArgumentException("zip_concat requires sequences of equal length; sequence 1"
                    + " has length " + rightSize + ", expected " + size);
        }
        if (size == 0) return Collections.emptyList();
        List<String> result = new ArrayList<String>(size);
        for (int row = 0; row < size; row++) {
            Object a = left.get(row);
            if (a instanceof Map<?, ?>) throw eventElement(0, row);
            Object b = right.get(row);
            if (b instanceof Map<?, ?>) throw eventElement(1, row);
            if (a instanceof Long && b instanceof Long) {
                result.add(((Long) a).longValue() + delimiter + ((Long) b).longValue());
            } else if (a instanceof String && b instanceof Double) {
                result.add((String) a + delimiter + ((Double) b).doubleValue());
            } else {
                result.add(String.valueOf(a) + delimiter + String.valueOf(b));
            }
        }
        return Collections.unmodifiableList(result);
    }

    private IllegalArgumentException eventElement(int column, int row) {
        return new IllegalArgumentException("zip_concat does not support event sequence elements"
                + " (column " + column + ", row " + row + ")");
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
