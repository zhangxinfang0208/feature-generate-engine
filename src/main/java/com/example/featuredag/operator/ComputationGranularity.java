package com.example.featuredag.operator;

/** C1：默认不允许下标复用。GATHER 只提供下标，REDUCE 依赖完整序列。 */
public enum ComputationGranularity {
    GENERAL, ELEMENT_WISE, GATHER, REDUCE
}
