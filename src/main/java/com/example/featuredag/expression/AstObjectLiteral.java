package com.example.featuredag.expression;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public final class AstObjectLiteral implements AstNode {
    private final Map<String, AstNode> fields;
    private final SourceSpan sourceSpan;

    public AstObjectLiteral(Map<String, AstNode> fields, SourceSpan sourceSpan) {
        Objects.requireNonNull(fields, "fields");
        Objects.requireNonNull(sourceSpan, "sourceSpan");
        this.fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        this.sourceSpan = sourceSpan;
    }

    public Map<String, AstNode> fields() {
        return fields;
    }

    @Override
    public SourceSpan sourceSpan() {
        return sourceSpan;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AstObjectLiteral)) return false;
        AstObjectLiteral that = (AstObjectLiteral) o;
        return Objects.equals(fields, that.fields)
                && Objects.equals(sourceSpan, that.sourceSpan);
    }

    @Override
    public int hashCode() {
        return Objects.hash(fields, sourceSpan);
    }

    @Override
    public String toString() {
        return "AstObjectLiteral[fields=" + fields + ", sourceSpan=" + sourceSpan + "]";
    }
}
