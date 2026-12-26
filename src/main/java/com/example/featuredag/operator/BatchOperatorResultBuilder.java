package com.example.featuredag.operator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 按输入行顺序组装 Batch 成功值和失败位置。 */
public final class BatchOperatorResultBuilder {
    private final int expectedRows;
    private final List<Object> values;
    private Map<Integer, RuntimeException> rowFailures;

    public BatchOperatorResultBuilder(int expectedRows) {
        if (expectedRows < 0) {
            throw new IllegalArgumentException("expectedRows must be non-negative");
        }
        this.expectedRows = expectedRows;
        this.values = new ArrayList<Object>(expectedRows);
    }

    public void addValue(Object value) {
        requireRemainingRow();
        values.add(value);
    }

    public void addFailure(RuntimeException failure) {
        requireRemainingRow();
        Objects.requireNonNull(failure, "failure");
        if (rowFailures == null) {
            rowFailures = new LinkedHashMap<Integer, RuntimeException>();
        }
        int rowIndex = values.size();
        values.add(null);
        rowFailures.put(rowIndex, failure);
    }

    /** 在添加当前行之前，将此前成功的探测行改为等价的只读投影，供下一节点复用。 */
    void projectPrevious(int row, SequenceList<?> projection) {
        requireRemainingRow();
        if (rowFailures != null && rowFailures.containsKey(row)) {
            throw new IllegalStateException("Cannot project a failed row");
        }
        values.set(row, projection);
    }

    public BatchOperatorResult build() {
        return build(null);
    }

    BatchOperatorResult build(PositionReuseStats stats) {
        if (values.size() != expectedRows) {
            throw new IllegalStateException(
                    "Batch result has " + values.size() + " rows, expected " + expectedRows);
        }
        return new BatchOperatorResult(ListBatchColumn.owned(values, stats),
                rowFailures == null ? Collections.<Integer, RuntimeException>emptyMap() : rowFailures);
    }

    private void requireRemainingRow() {
        if (values.size() >= expectedRows) {
            throw new IllegalStateException("Batch result already contains " + expectedRows + " rows");
        }
    }
}
