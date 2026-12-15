package com.example.featuredag.operator;

/** 两路有序下标求交的输出形式。 */
public enum IntersectionMode {
    /** 只累计命中数，不构建下标数组。 */
    COUNT,
    /** 保留完整的有序下标供下游复用。 */
    POSITIONS
}
