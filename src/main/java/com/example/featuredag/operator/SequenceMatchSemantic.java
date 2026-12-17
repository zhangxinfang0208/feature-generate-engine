package com.example.featuredag.operator;

/**
 * C1：等值序列匹配的逻辑语义。只有满足以下精确定义的算子才可声明。
 * 规划层还须校验参数类型、顺序、引用关系和实体域。
 */
public enum SequenceMatchSemantic implements OperatorSemantic {
    /** 按 Objects.equals 返回所有命中的逻辑下标，INT 下标严格递增，重复值保留每个位置。 */
    POSITIONS,
    /** 唯一参数为序列，返回其完整长度（INT）。 */
    LENGTH,
    /** 返回数值最小值，相等取最左输入，允许二元比较。 */
    MINIMUM,
    /** 按给定下标顺序切片，逐项校验所有下标，保留元素类型。 */
    SLICE,
    /** 取第一个标量元素，空序列失败。 */
    FIRST,
    /** 两个序列去重求交，按左侧首次出现顺序输出。 */
    INTERSECTION,
    /** 等长序列逐位置拼接，无配置时使用 #。 */
    ZIP,
    /** 按配置逐个计算数值差、单位换算和向上取整。 */
    DELTA,
    /** 数值加法，标量广播，浮点沿用精确十进制语义。 */
    ADD,
    /** 对上限截断后的正值取指定底数的对数。 */
    LOG_BASE,
    /** 向零截断成 BIGINT，越界失败。 */
    TO_BIGINT,
    /** 默认按首次出现顺序输出 value#count。 */
    GROUP_COUNT_CONCAT
}
