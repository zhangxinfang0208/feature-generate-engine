package com.example.featuredag.expression;

import java.util.Objects;

public final class AstFeatureRef implements AstNode {
    private final String featureName;
    private final SourceSpan sourceSpan;

    public AstFeatureRef(String featureName, SourceSpan sourceSpan) {
        Objects.requireNonNull(featureName, "featureName");
        Objects.requireNonNull(sourceSpan, "sourceSpan");
        this.featureName = featureName;
        this.sourceSpan = sourceSpan;
    }

    public String featureName() {
        return featureName;
    }

    @Override
    public SourceSpan sourceSpan() {
        return sourceSpan;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AstFeatureRef)) return false;
        AstFeatureRef that = (AstFeatureRef) o;
        return Objects.equals(featureName, that.featureName)
                && Objects.equals(sourceSpan, that.sourceSpan);
    }

    @Override
    public int hashCode() {
        return Objects.hash(featureName, sourceSpan);
    }

    @Override
    public String toString() {
        return "AstFeatureRef[featureName=" + featureName + ", sourceSpan=" + sourceSpan + "]";
    }
}
