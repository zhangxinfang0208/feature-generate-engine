package com.example.featuredag.operator.builtin;

import com.example.featuredag.operator.OperatorSemantic;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.operator.PositionReusableOperator;

import java.util.Collections;
import java.util.List;

/**
 * min：计算两个及以上数值标量或等长序列中的最小值，标量向序列广播。
 *
 * <p>比较采用精确十进制（BigDecimal），消除 Long 与 Double 混比时的精度歧义；
 * 相等时保留最左输入，并返回胜出参数的原数值载体。输出类型推断：
 * 按 DOUBLE &gt; BIGINT &gt; INT 取宽度上界。
 *
 * <p>由逐行适配器执行，在线批内可复用共享底表同一位置的计算结果。
 */
public final class MinOperator extends AbstractElementWiseOperator<Void>
        implements PositionReusableOperator {
    public MinOperator() {
        super("min", 2, Integer.MAX_VALUE, true,
                Collections.<OperatorSemantic>singletonList(SequenceMatchSemantic.MINIMUM));
    }

    @Override protected Object compute(List<Object> arguments, Void prepared, int index) {
        return OperatorSupport.selectExtreme(arguments, true, name());
    }
}
