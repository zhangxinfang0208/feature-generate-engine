package com.example.featuredag.operator;

/** 等值序列匹配的输出语义，首行扫描和后续索引查询使用同一种模式。 */
public enum SequenceMatchMode {
    /** 仅返回是否命中，值为 0 或 1。 */
    PRESENCE,
    /** 返回所有命中的次数，保留重复项。 */
    FREQUENCY
}
