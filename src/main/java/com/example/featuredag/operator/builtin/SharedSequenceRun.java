package com.example.featuredag.operator.builtin;

import com.example.featuredag.operator.BatchOperatorCall;

/**
 * 每个批次、每个输入列独占一个窗口。仅复用同组连续相同的序列对象，视图按自身引用区分。
 * 独立行不建索引，不把整个批次的序列保留在缓存中。
 */
final class SharedSequenceRun<T> {
    static final int MIN_SIZE = 32;
    private static final int MIN_ROWS = 4;

    private final BatchOperatorCall call;
    private final int column;
    private int group;
    private Object sequence;
    T index;

    SharedSequenceRun(BatchOperatorCall call, int column) {
        this.call = call;
        this.column = column;
    }

    boolean select(int row, Object input) {
        int currentGroup = call.layout().groupIndexAt(row);
        if (sequence == input && group == currentGroup && input != null) return true;

        sequence = null;
        index = null;
        if (input == null || call.rowCount() - row < MIN_ROWS) return false;
        for (int next = row + 1; next < row + MIN_ROWS; next++) {
            if (call.layout().groupIndexAt(next) != currentGroup
                    || call.arguments().get(column).valueAt(next) != input) return false;
        }
        sequence = input;
        group = currentGroup;
        return true;
    }
}
