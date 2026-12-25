package com.example.featuredag.operator;

/** 单节点一次 Batch 的位置复用统计，不保留输入、结果或表引用。 */
public final class PositionReuseStats {
    private final long visits;
    private final long lookups;
    private final long hits;
    private final int tables;

    PositionReuseStats(long visits, long lookups, long hits, int tables) {
        this.visits = visits;
        this.lookups = lookups;
        this.hits = hits;
        this.tables = tables;
    }

    /** 含探测及回退时完整成功的切片，表内失败计至出错位置。 */
    public long visits() { return visits; }
    public long computed() { return visits - hits; }
    public long lookups() { return lookups; }
    public long hits() { return hits; }
    public int tables() { return tables; }
}
