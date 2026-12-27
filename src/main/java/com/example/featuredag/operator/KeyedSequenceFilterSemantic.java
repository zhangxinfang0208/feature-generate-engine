package com.example.featuredag.operator;

import java.util.Objects;

/** 表示算子按一个候选 key 过滤序列，可参与“过滤后聚合”等物理改写。 */
public final class KeyedSequenceFilterSemantic implements OperatorSemantic {
    private final int sequenceInputIndex;
    private final int keyInputIndex;
    private final SequenceKeyDomain keyDomain;

    public KeyedSequenceFilterSemantic(
            int sequenceInputIndex,
            int keyInputIndex,
            SequenceKeyDomain keyDomain) {
        if (sequenceInputIndex < 0) {
            throw new IllegalArgumentException("sequenceInputIndex must be non-negative");
        }
        if (keyInputIndex < 0) {
            throw new IllegalArgumentException("keyInputIndex must be non-negative");
        }
        if (sequenceInputIndex == keyInputIndex) {
            throw new IllegalArgumentException("sequence and key inputs must be different");
        }
        Objects.requireNonNull(keyDomain, "keyDomain");
        this.sequenceInputIndex = sequenceInputIndex;
        this.keyInputIndex = keyInputIndex;
        this.keyDomain = keyDomain;
    }

    public int sequenceInputIndex() {
        return sequenceInputIndex;
    }

    public int keyInputIndex() {
        return keyInputIndex;
    }

    public SequenceKeyDomain keyDomain() {
        return keyDomain;
    }

    public int getSequenceInputIndex() { return sequenceInputIndex; }
    public int getKeyInputIndex() { return keyInputIndex; }
    public SequenceKeyDomain getKeyDomain() { return keyDomain; }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof KeyedSequenceFilterSemantic)) {
            return false;
        }
        KeyedSequenceFilterSemantic that = (KeyedSequenceFilterSemantic) other;
        return sequenceInputIndex == that.sequenceInputIndex
                && keyInputIndex == that.keyInputIndex
                && Objects.equals(keyDomain, that.keyDomain);
    }

    @Override
    public int hashCode() {
        return Objects.hash(sequenceInputIndex, keyInputIndex, keyDomain);
    }

    @Override
    public String toString() {
        return "KeyedSequenceFilterSemantic[sequenceInputIndex=" + sequenceInputIndex
                + ", keyInputIndex=" + keyInputIndex
                + ", keyDomain=" + keyDomain + "]";
    }
}
