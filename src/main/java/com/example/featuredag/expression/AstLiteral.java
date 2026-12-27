package com.example.featuredag.expression;

import java.util.Objects;

public final class AstLiteral implements AstNode {
    private final Object value;
    private final SourceSpan sourceSpan;

    public AstLiteral(Object value, SourceSpan sourceSpan) {
        Objects.requireNonNull(sourceSpan, "sourceSpan");
        this.value = value;
        this.sourceSpan = sourceSpan;
    }

    public Object value() {
        return value;
    }

    @Override
    public SourceSpan sourceSpan() {
        return sourceSpan;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AstLiteral)) return false;
        AstLiteral that = (AstLiteral) o;
        return Objects.equals(value, that.value)
                && Objects.equals(sourceSpan, that.sourceSpan);
    }

    @Override
    public int hashCode() {
        return Objects.hash(value, sourceSpan);
    }

    @Override
    public String toString() {
        return "AstLiteral[value=" + value + ", sourceSpan=" + sourceSpan + "]";
    }
}
