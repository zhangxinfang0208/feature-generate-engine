package com.example.featuredag.operator;

/**
 * 显式允许逐行适配器在一次在线候选批内复用成功的逐元素结果。
 * 同组、同源位置、同参数下，bindElement 必须等价于 Single，且结果可安全共享。
 * 切片内下标只用于错误定位。空序列和多条变化序列仍调用原 Single。
 */
public interface PositionReusableOperator extends OperatorDefinition, BorrowedArgumentsKernel {
}
