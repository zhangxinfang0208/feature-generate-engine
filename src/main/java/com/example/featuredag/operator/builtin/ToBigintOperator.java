package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.operator.BatchPositionReuse;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.PositionBuffer;
import com.example.featuredag.operator.SequenceList;

import java.util.List;

/**
 * to_bigint：把数值或十进制数字字符串标量/序列转换为 64 位 bigint 载体（java.lang.Long）。
 *
 * <p>本算子固定推断元素类型为独立的 DataType.BIGINT 并产出 Long；
 * 输入为序列时逐元素转换并保持长度与顺序。
 * 与 {@link ToIntOperator} 只差类型及载体宽度：小数部分向零截断（与 SQL CAST 语义一致），
 * 超出 long 范围直接失败而非回绕；字符串只在本显式转换入口解析，
 * 空串、非数字字符串和其他非数值输入在求值期拒绝。
 */
public final class ToBigintOperator extends AbstractNumericCastOperator implements BatchPositionReuse.Rows {
    public ToBigintOperator() {
        super("to_bigint", DataType.BIGINT);
    }

    @Override public PositionBuffer bindPositions(int size, int port, List<Object> row) {
        if (SequenceList.hasDoubles(row.get(0))) {
            return PositionBuffer.longs(size, (args, i) -> {
                try {
                    return OperatorSupport.truncatedLong(SequenceList.doubleAt(args.get(0), i), name());
                } catch (RuntimeException error) {
                    throw elementError(i, error);
                }
            });
        }
        return PositionBuffer.longs(size, (args, i) -> {
            Object value = ((OperatorSequence) args.get(0)).elementAt(i);
            try {
                return castElement(value).longValue();
            } catch (RuntimeException error) {
                throw elementError(i, error);
            }
        });
    }

    @Override
    Object castValue(Object value) {
        if (!DoubleSequence.canRead(value)) return super.castValue(value);
        List<?> input = (List<?>) value;
        long[] result = new long[input.size()];
        for (int i = 0; i < result.length; i++) {
            double element = DoubleSequence.read(input, i);
            try {
                result[i] = OperatorSupport.truncatedLong(element, name());
            } catch (RuntimeException error) {
                throw elementError(i, error);
            }
        }
        return new NumericSequences.Longs(result);
    }

    @Override
    Number castElement(Object value) {
        if (value instanceof Long) return (Long) value;
        if (OperatorSupport.isLongCarrier(value)) return Long.valueOf(((Number) value).longValue());
        return Long.valueOf(OperatorSupport.truncatedLong(value, name()));
    }
}
