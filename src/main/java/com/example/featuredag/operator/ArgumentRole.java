package com.example.featuredag.operator;

/** 描述序列参数的用途。实际类型、形状和实体域仍由逻辑推断决定。 */
public enum ArgumentRole {
    /** 逐元素取值。普通执行也支持标量广播和多列等长校验。 */
    ELEMENT,
    /** 整体传入，例如分桶边界或后缀序列。只有组内不变时才可绑定。 */
    SHARED,
    /** 需要与其他序列按位置对齐，不进入单条历史序列的位置复用。 */
    ALIGNED_SEQUENCE
}
