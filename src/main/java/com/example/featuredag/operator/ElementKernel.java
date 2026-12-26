package com.example.featuredag.operator;

import java.util.Collections;

/**
 * 绑定后的单个计算阶段。每个执行节点、请求组独占，不能放入计划或算子实例。
 * index 是当前切片内的下标，只能用于错误定位，不得参与业务计算。
 */
@FunctionalInterface
public interface ElementKernel {
    Object apply(Object value, int index);

    /** 按切片内下标读取一个元素。需要为读取异常补充位置的算子可沿用 Single 的包装方式。 */
    default Object applyAt(OperatorSequence input, int index) {
        return apply(input.elementAt(index), index);
    }

    /** 共享参数已在绑定时校验。需要额外空序列语义的扩展可覆盖。 */
    default Object empty() { return Collections.emptyList(); }
}
