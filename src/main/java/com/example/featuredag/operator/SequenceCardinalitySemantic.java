package com.example.featuredag.operator;

import java.util.Objects;

/** 表示算子返回某个序列输入的元素数量。 */
public final class SequenceCardinalitySemantic implements OperatorSemantic {
    private final int sequenceInputIndex;

    public SequenceCardinalitySemantic(int sequenceInputIndex) {
        if (sequenceInputIndex < 0) {
            throw new IllegalArgumentException("sequenceInputIndex must be non-negative");
        }
        this.sequenceInputIndex = sequenceInputIndex;
    }

    public int sequenceInputIndex() {
        return sequenceInputIndex;
    }

    public int getSequenceInputIndex() { return sequenceInputIndex; }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof SequenceCardinalitySemantic)) {
            return false;
        }
        SequenceCardinalitySemantic that = (SequenceCardinalitySemantic) other;
        return sequenceInputIndex == that.sequenceInputIndex;
    }

    @Override
    public int hashCode() {
        return Objects.hash(sequenceInputIndex);
    }

    @Override
    public String toString() {
        return "SequenceCardinalitySemantic[sequenceInputIndex=" + sequenceInputIndex + "]";
    }
}
