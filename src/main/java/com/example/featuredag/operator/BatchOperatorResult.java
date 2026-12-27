package com.example.featuredag.operator;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Batch 算子的逐行结果；结果行数必须与调用行数一致。 */
public final class BatchOperatorResult {
    private final BatchColumn values;
    private final Map<Integer, RuntimeException> rowFailures;

    public BatchOperatorResult(
            BatchColumn values,
            Map<Integer, RuntimeException> rowFailures) {
        Objects.requireNonNull(values, "values");
        Objects.requireNonNull(rowFailures, "rowFailures");
        Map<Integer, RuntimeException> normalizedFailures;
        if (rowFailures.isEmpty()) {
            normalizedFailures = Collections.emptyMap();
        } else {
            LinkedHashMap<Integer, RuntimeException> copiedFailures =
                    new LinkedHashMap<Integer, RuntimeException>();
            for (Map.Entry<Integer, RuntimeException> entry : rowFailures.entrySet()) {
                Integer rowIndex = Objects.requireNonNull(entry.getKey(), "rowFailures key");
                RuntimeException failure = Objects.requireNonNull(
                        entry.getValue(), "rowFailures[" + rowIndex + "]");
                if (rowIndex < 0 || rowIndex >= values.size()) {
                    throw new IllegalArgumentException(
                            "Failure row index " + rowIndex + " is outside 0.." + (values.size() - 1));
                }
                copiedFailures.put(rowIndex, failure);
            }
            normalizedFailures = Collections.unmodifiableMap(copiedFailures);
        }
        this.values = values;
        this.rowFailures = normalizedFailures;
    }

    public BatchOperatorResult(BatchColumn values) {
        this(values, Collections.<Integer, RuntimeException>emptyMap());
    }

    public BatchColumn values() {
        return values;
    }

    public Map<Integer, RuntimeException> rowFailures() {
        return rowFailures;
    }

    public boolean hasFailures() {
        return !rowFailures.isEmpty();
    }

    /** 统计随内置结果列交付，保留原有的双组件结构契约。 */
    public PositionReuseStats positionReuseStats() {
        return values instanceof ListBatchColumn ? ((ListBatchColumn) values).positionReuseStats() : null;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof BatchOperatorResult)) {
            return false;
        }
        BatchOperatorResult that = (BatchOperatorResult) other;
        return Objects.equals(values, that.values)
                && Objects.equals(rowFailures, that.rowFailures);
    }

    @Override
    public int hashCode() {
        return Objects.hash(values, rowFailures);
    }

    @Override
    public String toString() {
        return "BatchOperatorResult[values=" + values + ", rowFailures=" + rowFailures + "]";
    }
}
