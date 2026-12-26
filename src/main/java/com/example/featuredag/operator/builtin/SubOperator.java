package com.example.featuredag.operator.builtin;

import com.example.featuredag.operator.PositionReusableOperator;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * sub：数值标量或等长序列减法（左操作数减右操作数），标量向序列广播。
 *
 * <p>精确十进制求差后按输入载体定宽：双方均为整型载体时产出 Long（溢出直接失败
 * 不回绕，与 to_bigint 的失败语义一致），任一浮点载体产出 Double。
 * 类型推断按 DOUBLE &gt; BIGINT &gt; INT 取宽度上界。
 *
 * <p>由逐行适配器执行，在线批内可复用共享底表同一位置的计算结果。
 */
public final class SubOperator extends AbstractElementWiseOperator<Void>
        implements PositionReusableOperator {
    private static final List<String> PARAMETER_NAMES = Collections.unmodifiableList(
            Arrays.asList("value", "margin"));

    public SubOperator() {
        super("sub", 2);
    }

    @Override
    public List<String> parameterNames() {
        return PARAMETER_NAMES;
    }

    @Override protected Object compute(List<Object> arguments, Void prepared, int index) {
        Object left = arguments.get(0);
        Object right = arguments.get(1);
        BigDecimal difference = OperatorSupport.arithmeticOperand(left, name())
                .subtract(OperatorSupport.arithmeticOperand(right, name()));
        return OperatorSupport.arithmeticCarrier(difference, left, right, name());
    }
}
