package com.example.featuredag.expression;

import java.beans.ConstructorProperties;
import java.util.Objects;

public final class SourceSpan {
    private final int startOffset;
    private final int endOffset;

    @ConstructorProperties({"startOffset", "endOffset"})
    public SourceSpan(int startOffset, int endOffset) {
        if (startOffset < 0 || endOffset < startOffset) {
            throw new IllegalArgumentException("Invalid source span: " + startOffset + ".." + endOffset);
        }
        this.startOffset = startOffset;
        this.endOffset = endOffset;
    }

    public int startOffset() {
        return startOffset;
    }

    public int endOffset() {
        return endOffset;
    }

    public int getStartOffset() { return startOffset; }
    public int getEndOffset() { return endOffset; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof SourceSpan)) return false;
        SourceSpan that = (SourceSpan) o;
        return startOffset == that.startOffset && endOffset == that.endOffset;
    }

    @Override
    public int hashCode() {
        return Objects.hash(startOffset, endOffset);
    }

    @Override
    public String toString() {
        return "SourceSpan[startOffset=" + startOffset + ", endOffset=" + endOffset + "]";
    }
}
