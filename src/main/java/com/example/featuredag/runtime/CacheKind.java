package com.example.featuredag.runtime;

/** 运行时真实发生查找的缓存类别；请求共享 slot 复用不计作缓存命中。 */
public enum CacheKind {
    SEQUENCE_INDEX,
    SEQUENCE_COUNT,
    /** 每组每个分桶节点查询一次位置表。元素级复用见 dedupInputCount / uniqueInputCount。 */
    TIME_BUCKET,
    /** 通用逐元素链与时间分桶共享存储实现，独立记录观测统计。 */
    ELEMENT_WISE,
    /** 独立逐元素节点按位置查找，puts 表示建表次数。 */
    STANDALONE_POSITION
}
