package com.example.featuredag.runtime;

import java.util.AbstractList;
import java.util.BitSet;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.function.IntFunction;

/**
 * C1/C9：解码时一次写入独占的候选列并记录缺失标记，绑定时可直接复用。
 * 不保留解码函数或外部列，单元内的只读序列遵循请求的借用约定。
 */
public final class DecodedCandidateColumn extends AbstractList<Object> implements RandomAccess {
    private final Object[] values;
    private final MissingRows missingRows;

    public DecodedCandidateColumn(int size, IntFunction<?> decodeCell) {
        if (size < 0) throw new IllegalArgumentException("size must be non-negative");
        Objects.requireNonNull(decodeCell, "decodeCell");
        values = new Object[size];
        BitSet missing = null;
        for (int i = 0; i < size; i++) {
            values[i] = decodeCell.apply(i);
            if (values[i] == null) {
                if (missing == null) missing = new BitSet();
                missing.set(i);
            }
        }
        missingRows = MissingRows.owned(missing, size);
    }

    @Override public int size() { return values.length; }
    @Override public Object get(int index) { return values[index]; }
    MissingRows missingRows() { return missingRows; }
}
