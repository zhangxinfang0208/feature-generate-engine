package com.example.featuredag.operator;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 显式允许逐行适配器在一次在线候选批内复用成功的逐元素结果。
 * 同组、同源位置、同参数下，bindElement 必须等价于 Single，且结果可安全共享。
 * 数值包装类型按同类型同值匹配，其他参数按引用匹配。成功的 Single 列表应支持稳定的按下标读取。
 * 切片内下标只用于错误定位。空序列和多条变化序列仍调用原 Single。
 */
public interface PositionReusableOperator extends OperatorDefinition, BorrowedArgumentsKernel, BatchPositionReuse.Rows {
    /** 只在确认建表时调用。默认复用扩展算子的元素内核，固定类型可提供原语实现。 */
    default PositionBuffer bindPositions(int size, int port, List<Object> row) {
        List<Object> parameters = Arrays.asList(row.toArray());
        parameters.set(port, Collections.emptyList());
        ElementKernel kernel = bindElement(port, parameters);
        return PositionBuffer.objects(size, (args, i) -> kernel.applyAt((OperatorSequence) args.get(port), i));
    }
}
