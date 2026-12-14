package com.example.featuredag.operator;

/**
 * C1：等值序列匹配的逻辑语义。只有满足以下精确定义的算子才可声明。
 * 规划层还须校验参数类型、顺序、引用关系和实体域。
 */
public enum SequenceMatchSemantic implements OperatorSemantic {
    /** 参数为序列和目标，按 Objects.equals 返回所有逻辑下标，包含重复项。 */
    POSITIONS,
    /** 唯一参数为序列，返回其完整长度（INT）。 */
    LENGTH,
    /** 返回数值最小值，相等取最左输入，允许二元比较。 */
    MINIMUM,
    /** 按给定下标顺序切片，逐项校验所有下标，保留元素类型。 */
    SLICE,
    /** 取第一个标量元素，空序列失败。 */
    FIRST
}
