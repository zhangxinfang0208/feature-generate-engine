package com.example.featuredag.operator;

import com.example.featuredag.internal.Jdk8Compat;

import java.util.List;
import java.util.Objects;

/** 已完成广播对齐的 Batch 算子调用。每个参数列都必须与布局具有相同行数。 */
public final class BatchOperatorCall {
    private final BatchLayout layout;
    private final List<BatchColumn> arguments;

    public BatchOperatorCall(BatchLayout layout, List<BatchColumn> arguments) {
        Objects.requireNonNull(layout, "layout");
        List<BatchColumn> copiedArguments = Jdk8Compat.copyOfList(arguments);
        for (int index = 0; index < copiedArguments.size(); index++) {
            BatchColumn argument = Objects.requireNonNull(
                    copiedArguments.get(index), "arguments[" + index + "]");
            if (argument.size() != layout.rowCount()) {
                throw new IllegalArgumentException(
                        "Batch argument " + index + " has size " + argument.size()
                                + ", expected " + layout.rowCount());
            }
        }
        this.layout = layout;
        this.arguments = copiedArguments;
    }

    public BatchLayout layout() {
        return layout;
    }

    public List<BatchColumn> arguments() {
        return arguments;
    }

    public int rowCount() {
        return layout.rowCount();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof BatchOperatorCall)) {
            return false;
        }
        BatchOperatorCall that = (BatchOperatorCall) other;
        return Objects.equals(layout, that.layout)
                && Objects.equals(arguments, that.arguments);
    }

    @Override
    public int hashCode() {
        return Objects.hash(layout, arguments);
    }

    @Override
    public String toString() {
        return "BatchOperatorCall[layout=" + layout + ", arguments=" + arguments + "]";
    }
}
