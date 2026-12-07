package com.example.featuredag.runtime;

import java.util.BitSet;

/** C9：槽位缺失状态独立于有效值；同域直接共享，不为全有效/全缺失批次保存逐行标记。 */
final class MissingRows {
    static final MissingRows ALL = new MissingRows(null);
    private final BitSet rows;

    private MissingRows(BitSet rows) {
        this.rows = rows;
    }

    /** 接管调用方新建的位图。空域没有受影响行。 */
    static MissingRows owned(BitSet rows, int size) {
        if (rows == null || rows.isEmpty()) return null;
        return rows.nextClearBit(0) >= size ? ALL : new MissingRows(rows);
    }

    boolean contains(int row) { return this == ALL || rows.get(row); }
    boolean covers(int from, int to) { return this == ALL || rows.nextClearBit(from) >= to; }
    int first() { return this == ALL ? 0 : rows.nextSetBit(0); }

    MissingRows broadcastGroups(ExecutionContext context) {
        if (context.candidateCount() == 0) return null;
        if (this == ALL) return ALL;
        BitSet candidates = new BitSet();
        for (int group = rows.nextSetBit(0); group >= 0; group = rows.nextSetBit(group + 1)) {
            candidates.set(context.candidateGroupStart(group), context.candidateGroupEnd(group));
        }
        return owned(candidates, context.candidateCount());
    }

    static MissingRows union(MissingRows left, MissingRows right, int size) {
        if (left == null || left == right) return right;
        if (right == null) return left;
        if (left == ALL || right == ALL) return ALL;
        BitSet both = (BitSet) left.rows.clone();
        both.or(right.rows);
        return owned(both, size);
    }
}
