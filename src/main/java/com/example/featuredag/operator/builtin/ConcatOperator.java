package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.FloatingDecimalText;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.BorrowedArgumentsKernel;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorSequence;

import java.util.List;
import java.util.Map;

/** 拼接两个或更多标量值，可用末尾对象字面量覆盖分隔符。 */
public final class ConcatOperator extends AbstractBuiltinOperator implements BorrowedArgumentsKernel {
    private static final String DEFAULT_DELIMITER = "#";
    // 两种常用分隔符各保留至多 510 个固定字符串，不缓存请求数据或任意配置。
    private static final int MAX_FLAGS = 8;
    private static final String[] DEFAULT_FLAGS = flagStrings(DEFAULT_DELIMITER);
    private static final String[] UNDERSCORE_FLAGS = flagStrings("_");

    public ConcatOperator() {
        super("concat", 2, Integer.MAX_VALUE, true, false);
    }

    @Override
    public OperatorInference infer(List<OperatorInputMetadata> inputs) {
        int valueCount = valueCount(inputs);
        if (valueCount < 2) {
            throw new IllegalArgumentException("concat requires at least two scalar values");
        }
        for (int index = 0; index < valueCount; index++) {
            OperatorInputMetadata input = inputs.get(index);
            if (input.valueShape() != ValueShape.SCALAR
                    || input.outputType() == DataType.OBJECT
                    || input.outputType() == DataType.EVENT_SEQUENCE) {
                throw new IllegalArgumentException(
                        "concat expects scalar value at argument " + index
                                + ", got shape=" + input.valueShape()
                                + ", type=" + input.outputType());
            }
        }
        // C6：标量拼接固定产出 STRING/SCALAR，实体域取全部值参数与配置参数的并集。
        return OperatorSupport.fixedInference(inputs, DataType.STRING, ValueShape.SCALAR);
    }

    @Override
    public Object evaluate(List<Object> arguments) {
        int valueCount = arguments.size();
        String delimiter = DEFAULT_DELIMITER;
        Object last = arguments.get(arguments.size() - 1);
        // 与 zip_concat 保持一致：只有末尾 Map 才解释为配置，其余位置的 Map 一律非法。
        if (last instanceof Map<?, ?>) {
            valueCount--;
            Object configured = ((Map<?, ?>) last).get("delimiter");
            if (configured != null) delimiter = String.valueOf(configured);
        }
        if (valueCount < 2) {
            throw new IllegalArgumentException("concat requires at least two scalar values");
        }

        if (valueCount <= MAX_FLAGS) {
            String[] table = "_".equals(delimiter) ? UNDERSCORE_FLAGS
                    : DEFAULT_DELIMITER.equals(delimiter) ? DEFAULT_FLAGS : null;
            if (table != null) {
                String flags = lookupFlags(arguments, valueCount, table);
                if (flags != null) return flags;
            }
        }

        StringBuilder result = new StringBuilder();
        for (int index = 0; index < valueCount; index++) {
            Object value = arguments.get(index);
            if (index > 0) result.append(delimiter);
            // 计数可能超过 1，直接写入十进制字符，避免为每个整数构造临时字符串。
            if (value instanceof Integer) {
                result.append(((Integer) value).intValue());
                continue;
            }
            if (value instanceof Long) {
                result.append(((Long) value).longValue());
                continue;
            }
            if (value instanceof List<?> || value instanceof OperatorSequence) {
                throw new IllegalArgumentException(
                        "concat expects scalar value at argument " + index
                                + ", got sequence");
            }
            if (value instanceof Map<?, ?>) {
                throw new IllegalArgumentException(
                        "concat does not support object value at argument " + index);
            }
            result.append(FloatingDecimalText.formatObject(value));
        }
        return result.toString();
    }

    private static String lookupFlags(List<Object> arguments, int count, String[] table) {
        // 起始位 1 标记长度，保留前导零，例如 0_1 和 0_0_1 的下标分别为 5 和 9。
        int code = 1;
        for (int i = 0; i < count; i++) {
            Object value = arguments.get(i);
            if (!(value instanceof Integer)) return null;
            int bit = ((Integer) value).intValue();
            if (bit != 0 && bit != 1) return null;
            code = (code << 1) | bit;
        }
        return table[code];
    }

    private static String[] flagStrings(String delimiter) {
        String[] table = new String[1 << (MAX_FLAGS + 1)];
        table[2] = "0";
        table[3] = "1";
        for (int code = 4; code < table.length; code++) {
            table[code] = table[code >>> 1] + delimiter + (code & 1);
        }
        return table;
    }

    private static int valueCount(List<OperatorInputMetadata> inputs) {
        int count = inputs.size();
        if (inputs.get(count - 1).valueShape() == ValueShape.OBJECT) count--;
        return count;
    }
}
