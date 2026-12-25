package com.example.featuredag.operator.builtin;

import com.example.featuredag.operator.OperatorSemantic;
import com.example.featuredag.operator.PositionBuffer;
import com.example.featuredag.operator.PositionReusableOperator;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.operator.SequenceMatchSemantic;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * add：数值标量或等长序列加法，标量向序列广播。
 *
 * <p>普通整型载体及安全范围内的整数值 Double 走精确加法，其余走十进制；双方均为整型载体时产出 Long（溢出直接失败
 * 不回绕，与 to_bigint 的失败语义一致），任一浮点载体产出 Double。
 * 类型推断按 DOUBLE &gt; BIGINT &gt; INT 取宽度上界。
 *
 * <p>广播整数在每次序列调用前绑定。小数、非有限值及越界值保留标量校验与十进制语义。
 */
public final class AddOperator extends AbstractElementWiseOperator<Void>
        implements PositionReusableOperator {
    private static final List<String> PARAMETER_NAMES = Collections.unmodifiableList(
            Arrays.asList("value", "addend"));

    public AddOperator() {
        super("add", 2,
                java.util.Collections.<OperatorSemantic>singletonList(SequenceMatchSemantic.ADD));
    }

    @Override
    public List<String> parameterNames() {
        return PARAMETER_NAMES;
    }

    @Override protected Object compute(List<Object> arguments, Void prepared, int index) {
        return sum(arguments.get(0), arguments.get(1));
    }

    @Override protected Object evaluatePrepared(List<Object> arguments, Void prepared) {
        Object left = arguments.get(0);
        Object right = arguments.get(1);
        if (DoubleSequence.canRead(left) && smallInteger(right)) {
            return broadcast((List<?>) left, (Number) right, true);
        }
        if (DoubleSequence.canRead(right) && smallInteger(left)) {
            return broadcast((List<?>) right, (Number) left, false);
        }
        return super.evaluatePrepared(arguments, prepared);
    }

    @Override public PositionBuffer bindPositions(int size, int port, List<Object> row) {
        Object scalar = row.get(1 - port);
        if (!SequenceList.hasDoubles(row.get(port)) || !smallInteger(scalar)) {
            return PositionReusableOperator.super.bindPositions(size, port, row);
        }
        Number number = (Number) scalar;
        return PositionBuffer.doubles(size, (args, i) -> {
            try {
                return addScalar(SequenceList.doubleAt(args.get(port), i), number, port == 0);
            } catch (RuntimeException error) {
                throw elementError(i, error);
            }
        });
    }

    private static double addScalar(double x, Number scalar, boolean sequenceFirst) {
        if (smallInteger(x)) return (long) x + scalar.longValue();
        return (Double) (sequenceFirst ? decimalSum(x, scalar) : decimalSum(scalar, x));
    }

    private List<Double> broadcast(List<?> sequence, Number scalar, boolean sequenceFirst) {
        double[] result = new double[sequence.size()];
        for (int i = 0; i < result.length; i++) {
            try {
                result[i] = addScalar(DoubleSequence.read(sequence, i), scalar, sequenceFirst);
            } catch (RuntimeException error) {
                throw elementError(i, error);
            }
        }
        return new NumericSequences.Doubles(result);
    }

    static Object sum(Object left, Object right) {
        if ((left instanceof Double || right instanceof Double) && smallInteger(left) && smallInteger(right)) {
            return Double.valueOf((double) (((Number) left).longValue() + ((Number) right).longValue()));
        }
        // C6：仅对可无损表示为 long 的载体走快路径，保持 Long 输出与溢出失败语义。
        if (OperatorSupport.isLongCarrier(left) && OperatorSupport.isLongCarrier(right)) {
            try {
                return Long.valueOf(Math.addExact(
                        ((Number) left).longValue(), ((Number) right).longValue()));
            } catch (ArithmeticException overflow) {
                // 失败时回到精确路径，保留原有异常类型及完整结果文本；BigInteger 也始终走该路径。
            }
        }
        return decimalSum(left, right);
    }

    private static Object decimalSum(Object left, Object right) {
        BigDecimal sum = OperatorSupport.arithmeticOperand(left, "add")
                .add(OperatorSupport.arithmeticOperand(right, "add"));
        return OperatorSupport.arithmeticCarrier(sum, left, right, "add");
    }

    // 两个绝对值不超过 2^52 的整数相加仍精确。先转 long 可将 -0.0 规范为 +0.0。
    private static boolean smallInteger(Object value) {
        return (value instanceof Double || OperatorSupport.isLongCarrier(value))
                && smallInteger(((Number) value).doubleValue());
    }

    private static boolean smallInteger(double value) {
        return Math.abs(value) <= 0x1.0p52 && value == (long) value;
    }
}
