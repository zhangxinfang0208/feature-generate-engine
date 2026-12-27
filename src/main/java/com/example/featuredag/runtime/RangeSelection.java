package com.example.featuredag.runtime;

import com.example.featuredag.internal.Jdk8Compat;

import java.util.Objects;

public final class RangeSelection implements SequenceSelection {
    private final int startInclusive;
    private final int endExclusive;

    public RangeSelection(int startInclusive, int endExclusive) {
        if (startInclusive < 0 || endExclusive < startInclusive) {
            throw new IllegalArgumentException("Invalid range " + startInclusive + ".." + endExclusive);
        }
        this.startInclusive = startInclusive;
        this.endExclusive = endExclusive;
    }

    public int startInclusive() { return startInclusive; }
    public int endExclusive() { return endExclusive; }

    public int getStartInclusive() { return startInclusive; }
    public int getEndExclusive() { return endExclusive; }

    @Override public int size() { return endExclusive - startInclusive; }

    @Override public int baseIndexAt(int logicalIndex) {
        if (logicalIndex < 0 || logicalIndex >= size()) throw Jdk8Compat.indexOutOfBounds(logicalIndex);
        return startInclusive + logicalIndex;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof RangeSelection)) return false;
        RangeSelection other = (RangeSelection) obj;
        return startInclusive == other.startInclusive
                && endExclusive == other.endExclusive;
    }

    @Override
    public int hashCode() {
        return Objects.hash(startInclusive, endExclusive);
    }

    @Override
    public String toString() {
        return "RangeSelection[startInclusive=" + startInclusive
                + ", endExclusive=" + endExclusive + "]";
    }
}
