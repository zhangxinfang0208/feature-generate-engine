package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.ArgumentRole;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.BatchOperatorResultBuilder;
import com.example.featuredag.operator.BatchPositionReuse;
import com.example.featuredag.operator.FloatingDecimalText;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorSemantic;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.PositionBatchKernel;
import com.example.featuredag.operator.PositionBuffer;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.operator.StringSequence;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 逐位置拼接两个或更多等长序列，可用末尾对象字面量覆盖分隔符。 */
public final class ZipConcatOperator extends AbstractBuiltinOperator
        implements PositionBatchKernel {
    public ZipConcatOperator() {
        super("zip_concat", 2, Integer.MAX_VALUE, true, true,
                Collections.<OperatorSemantic>singletonList(SequenceMatchSemantic.ZIP));
    }

    @Override public ArgumentRole argumentRole(int argument) {
        return ArgumentRole.ALIGNED_SEQUENCE;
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
    public BatchOperatorResult evaluateBatch(BatchOperatorCall call, boolean reuseEnabled) {
        BatchOperatorResultBuilder result = new BatchOperatorResultBuilder(call.rowCount());
        BatchPositionReuse reuse = BatchPositionReuse.forNative(call, result, reuseEnabled, new ZipRows());
        // 同组、同序列身份、同分隔符的组合只拼接一次，随后按 Batch 原行序复用结果。
        Map<ZipBatchKey, List<?>> values = new HashMap<ZipBatchKey, List<?>>();
        // 复用路径保留最近一次成功的原生键与结果，连续重复命中时跳过新建键与哈希查找。
        ZipBatchKey lastKey = null;
        List<?> lastValue = null;
        // 临时行只在本次同步求值中借用。缓存键和输出都不能保留这个可变数组。
        Object[] rowArguments = new Object[call.arguments().size()];
        List<Object> arguments = Arrays.asList(rowArguments);
        Object[] normalized = reuse == null ? null : new Object[rowArguments.length + 1];
        List<Object> all = normalized == null ? null : Arrays.asList(normalized);
        List<Object> configuredRow = all == null ? null : all.subList(0, rowArguments.length);
        for (int rowIndex = 0; rowIndex < call.rowCount(); rowIndex++) {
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
                List<Object> row = sequenceCount == rowArguments.length ? all : configuredRow;
                if (reuse != null && rowArguments[0] instanceof SequenceList<?>) {
                    System.arraycopy(rowArguments, 0, normalized, 0, sequenceCount);
                    normalized[sequenceCount] = delimiter;
                    List<?> projected = reuse.tryAligned(rowIndex, row, sequenceCount);
                    if (projected != null) {
                        if (reuse.isProvisional(projected)) {
                            values.put(new ZipBatchKey(groupIndex, rowArguments, sequenceCount, delimiter), projected);
                        }
                        result.addValue(projected);
                        continue;
                    }
                }
                ZipBatchKey key = null;
                List<?> value;
                if (reuse != null && lastKey != null
                        && lastKey.matches(groupIndex, rowArguments, sequenceCount, delimiter)) {
                    value = lastValue;
                } else {
                    key = new ZipBatchKey(groupIndex, rowArguments, sequenceCount, delimiter);
                    value = values.get(key);
                }
                boolean cached = value != null;
                if (!cached) {
                    value = zipSequences(arguments, sequenceCount, delimiter);
                    values.put(key, value);
                }
                if (reuse != null) {
                    if (key != null) {
                        lastKey = key;
                        lastValue = value;
                    }
                    reuse.recordNativeRow(rowIndex, row, sequenceCount, value, cached);
                }
                result.addValue(value);
            } catch (RuntimeException error) {
                result.addFailure(error);
            }
        }
        return BatchPositionReuse.finish(result, reuse);
    }

    /** 列顺序、各列底表和分隔符均参与绑定。每行各列的完整下标已由复用器核对。 */
    private final class ZipRows implements BatchPositionReuse.Rows {
        @Override public Object evaluate(List<Object> row) {
            int count = row.size() - 1;
            return zipSequences(row, count, (String) row.get(count));
        }

        @Override public PositionBuffer bindPositions(int size, int port, List<Object> row) {
            int count = row.size() - 1;
            String delimiter = (String) row.get(count);
            if (count == 2) {
                return PositionBuffer.strings(size, (args, i) ->
                        joinPairAt((List<?>) args.get(0), (List<?>) args.get(1), delimiter, i));
            }
            StringBuilder joined = buffer(count, delimiter);
            return PositionBuffer.strings(size, (args, i) -> joinAt(args, count, delimiter, joined, i));
        }
    }

    // 内部切片的 elementAt 委托给 get，外部同时实现两种协议时仍优先使用 elementAt。
    private static boolean canReadList(Object value) {
        return value instanceof List<?>
                && (!(value instanceof OperatorSequence) || value instanceof SequenceList<?>);
    }

    private List<String> zipSequences(
            List<Object> arguments,
            int sequenceCount,
            String delimiter) {
        if (sequenceCount == 2) {
            Object left = arguments.get(0);
            Object right = arguments.get(1);
            if (canReadList(left) && canReadList(right)) {
                return zipPair((List<?>) left, (List<?>) right, delimiter);
            }
        }
        List<?>[] columns = new List<?>[sequenceCount];
        int size = -1;
        for (int index = 0; index < sequenceCount; index++) {
            Object sequence = arguments.get(index);
            // 引擎切片 Selection 的 elementAt 直接委托给 get，不再为每个切片创建适配器。
            // 外部双协议视图仍优先读取 elementAt，不能假定它与 List.get 等价。
            if (sequence instanceof OperatorSequence && !(sequence instanceof SequenceList<?>)) {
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
        StringBuilder joined = buffer(sequenceCount, delimiter);
        List<List<?>> inputs = Arrays.asList(columns);
        // 构造期间同步逐项生成字符串，不保留输入、回调或缓冲。
        return new StringSequence(size, row -> joinAt(inputs, sequenceCount, delimiter, joined, row));
    }

    private static StringBuilder buffer(int count, String delimiter) {
        long estimate = 20L * count + (long) (count - 1) * delimiter.length();
        return new StringBuilder((int) Math.min(256L, estimate));
    }

    private String joinAt(List<?> columns, int count, String delimiter, StringBuilder joined, int row) {
        joined.setLength(0);
        for (int column = 0; column < count; column++) {
            if (column > 0) joined.append(delimiter);
            List<?> source = (List<?>) columns.get(column);
            if (source instanceof DoubleSequence) {
                appendDouble(joined, ((DoubleSequence) source).doubleAt(row));
                continue;
            }
            if (source instanceof NumericSequences.Longs) {
                joined.append(((NumericSequences.Longs) source).longAt(row));
                continue;
            }
            if (SequenceList.hasLongs(source)) {
                joined.append(SequenceList.longAt(source, row));
                continue;
            }
            if (SequenceList.hasDoubles(source)) {
                appendDouble(joined, SequenceList.doubleAt(source, row));
                continue;
            }
            Object value = source.get(row);
            // 统一使用跨 JDK 一致的浮点十进制格式；JDK 21 上直接内联到 Double/Float.toString。
            if (value instanceof Double) joined.append(FloatingDecimalText.formatDouble(((Double) value).doubleValue()));
            else if (value instanceof Long) joined.append(((Long) value).longValue());
            else if (value instanceof Integer) joined.append(((Integer) value).intValue());
            else if (value instanceof Float) joined.append(FloatingDecimalText.formatFloat(((Float) value).floatValue()));
            else if (value instanceof Map<?, ?>) {
                throw eventElement(column, row);
            } else joined.append(value);
        }
        return joined.toString();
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
        // StringSequence 立即逐项生成字符串，不持有输入、回调或借用的底表。
        if (right instanceof NumericSequences.Longs) {
            NumericSequences.Longs numbers = (NumericSequences.Longs) right;
            return new StringSequence(size, row -> {
                Object a = left.get(row);
                if (a instanceof Map<?, ?>) throw eventElement(0, row);
                return FloatingDecimalText.formatObject(a) + delimiter + numbers.longAt(row);
            });
        }
        if (right instanceof DoubleSequence) {
            DoubleSequence numbers = (DoubleSequence) right;
            return new StringSequence(size, row -> {
                Object a = left.get(row);
                if (a instanceof Map<?, ?>) throw eventElement(0, row);
                return joinDouble(FloatingDecimalText.formatObject(a), delimiter, numbers.doubleAt(row));
            });
        }
        return new StringSequence(size, row -> joinPairAt(left, right, delimiter, row));
    }

    private String joinPairAt(List<?> left, List<?> right, String delimiter, int row) {
        Object a = left.get(row);
        if (a instanceof Map<?, ?>) throw eventElement(0, row);
        if (SequenceList.hasLongs(right)) {
            return FloatingDecimalText.formatObject(a) + delimiter + SequenceList.longAt(right, row);
        }
        if (SequenceList.hasDoubles(right)) {
            return joinDouble(FloatingDecimalText.formatObject(a), delimiter, SequenceList.doubleAt(right, row));
        }
        Object b = right.get(row);
        if (b instanceof Map<?, ?>) throw eventElement(1, row);
        if (a instanceof Long && b instanceof Long) {
            return ((Long) a).longValue() + delimiter + ((Long) b).longValue();
        }
        if (a instanceof String && b instanceof Double) {
            return joinDouble((String) a, delimiter, ((Double) b).doubleValue());
        }
        return FloatingDecimalText.formatObject(a) + delimiter + FloatingDecimalText.formatObject(b);
    }

    private static String joinDouble(String prefix, String delimiter, double value) {
        int whole = (int) value;
        if (isPlainInteger(value, whole)) {
            return prefix + delimiter + whole + ".0";
        }
        return prefix + delimiter + FloatingDecimalText.formatDouble(value);
    }

    private static void appendDouble(StringBuilder joined, double value) {
        int whole = (int) value;
        if (isPlainInteger(value, whole)) {
            joined.append(whole).append(".0");
        } else {
            joined.append(FloatingDecimalText.formatDouble(value));
        }
    }

    // Double.toString 对绝对值小于 1e7 的整数保留 .0。Double.compare 区分 -0.0 与 0.0。
    private static boolean isPlainInteger(double value, int whole) {
        return whole > -10_000_000 && whole < 10_000_000 && Double.compare(value, whole) == 0;
    }

    private IllegalArgumentException eventElement(int column, int row) {
        return new IllegalArgumentException("zip_concat does not support event sequence elements"
                + " (column " + column + ", row " + row + ")");
    }

    private static final class ZipBatchKey {
        private final int groupIndex;
        private final Object first;
        private final Object second;
        private final Object[] remaining;
        private final String delimiter;
        private final int hashCode;

        private ZipBatchKey(int groupIndex, Object[] sequences, int sequenceCount, String delimiter) {
            this.groupIndex = groupIndex;
            // 两列直接保留引用。宽表只复制剩余的序列引用，排除末尾配置。
            this.first = sequences[0];
            this.second = sequences[1];
            this.remaining = sequenceCount == 2 ? null : Arrays.copyOfRange(sequences, 2, sequenceCount);
            this.delimiter = delimiter;
            int hash = 31 * groupIndex + delimiter.hashCode();
            for (int i = 0; i < sequenceCount; i++) {
                hash = 31 * hash + System.identityHashCode(sequences[i]);
            }
            this.hashCode = hash;
        }

        private boolean matches(int groupIndex, Object[] sequences, int sequenceCount, String delimiter) {
            return matchesPrefix(groupIndex, sequences[0], sequences[1], delimiter)
                    && matchesRemaining(sequences, 2, sequenceCount - 2);
        }

        private boolean matchesPrefix(int groupIndex, Object first, Object second, String delimiter) {
            return this.groupIndex == groupIndex
                    && this.first == first
                    && this.second == second
                    && this.delimiter.equals(delimiter);
        }

        private boolean matchesRemaining(Object[] sequences, int offset, int length) {
            if (remaining == null) return length == 0;
            if (remaining.length != length) return false;
            for (int index = 0; index < length; index++) {
                if (remaining[index] != sequences[offset + index]) return false;
            }
            return true;
        }

        @Override
        public boolean equals(Object value) {
            if (this == value) return true;
            if (!(value instanceof ZipBatchKey)) return false;
            ZipBatchKey other = (ZipBatchKey) value;
            if (!matchesPrefix(other.groupIndex, other.first, other.second, other.delimiter)) {
                return false;
            }
            return other.remaining == null
                    ? remaining == null
                    : matchesRemaining(other.remaining, 0, other.remaining.length);
        }

        @Override
        public int hashCode() {
            return hashCode;
        }
    }
}
