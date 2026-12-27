package com.example.featuredag.expression;

import com.example.featuredag.internal.Jdk8Compat;

import java.util.List;
import java.util.Objects;

public final class AstArrayLiteral implements AstNode {
    private final List<AstNode> elements;
    private final SourceSpan sourceSpan;

    public AstArrayLiteral(List<AstNode> elements, SourceSpan sourceSpan) {
        Objects.requireNonNull(elements, "elements");
        Objects.requireNonNull(sourceSpan, "sourceSpan");
        this.elements = Jdk8Compat.copyOfList(elements);
        this.sourceSpan = sourceSpan;
    }

    public List<AstNode> elements() {
        return elements;
    }

    @Override
    public SourceSpan sourceSpan() {
        return sourceSpan;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AstArrayLiteral)) return false;
        AstArrayLiteral that = (AstArrayLiteral) o;
        return Objects.equals(elements, that.elements)
                && Objects.equals(sourceSpan, that.sourceSpan);
    }

    @Override
    public int hashCode() {
        return Objects.hash(elements, sourceSpan);
    }

    @Override
    public String toString() {
        return "AstArrayLiteral[elements=" + elements + ", sourceSpan=" + sourceSpan + "]";
    }
}
