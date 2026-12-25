package com.example.featuredag.operator;

/** 只读 Batch 列；常量和 request-to-candidate 广播可以通过虚拟列实现而无需复制。 */
public interface BatchColumn {
    int size();

    Object valueAt(int rowIndex);

    /**
     * 返回与 reference 共用底表的已生成切片长度。仅供估算建表成本，不参与取值或命中判断。
     * 虚拟列和扩展列默认不可预读，未知时返回 0。
     */
    default int selectionSizeAt(int rowIndex, Object reference) {
        return 0;
    }
}
