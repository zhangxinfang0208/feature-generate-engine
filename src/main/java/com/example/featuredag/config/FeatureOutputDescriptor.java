package com.example.featuredag.config;

import java.beans.ConstructorProperties;
import java.util.Objects;

public final class FeatureOutputDescriptor {
    private final String featureName;
    private final String storeName;
    private final int order;
    private final int declarationIndex;
    private final Integer sequenceMaxLength;

    public FeatureOutputDescriptor(
            String featureName,
            String storeName,
            int order,
            int declarationIndex) {
        this(featureName, storeName, order, declarationIndex, null);
    }

    @ConstructorProperties({"featureName", "storeName", "order", "declarationIndex", "sequenceMaxLength"})
    public FeatureOutputDescriptor(
            String featureName,
            String storeName,
            int order,
            int declarationIndex,
            Integer sequenceMaxLength) {
        featureName = requireText(featureName, "featureName");
        storeName = requireText(storeName, "storeName");
        if (declarationIndex < 0) {
            throw new IllegalArgumentException("declarationIndex must not be negative");
        }
        if (sequenceMaxLength != null && sequenceMaxLength <= 0) {
            throw new IllegalArgumentException("sequenceMaxLength must be positive");
        }
        this.featureName = featureName;
        this.storeName = storeName;
        this.order = order;
        this.declarationIndex = declarationIndex;
        this.sequenceMaxLength = sequenceMaxLength;
    }

    public String featureName() {
        return featureName;
    }

    public String storeName() {
        return storeName;
    }

    public int order() {
        return order;
    }

    public int declarationIndex() {
        return declarationIndex;
    }

    public Integer sequenceMaxLength() {
        return sequenceMaxLength;
    }

    public String getFeatureName() { return featureName; }
    public String getStoreName() { return storeName; }
    public int getOrder() { return order; }
    public int getDeclarationIndex() { return declarationIndex; }
    public Integer getSequenceMaxLength() { return sequenceMaxLength; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof FeatureOutputDescriptor)) return false;
        FeatureOutputDescriptor that = (FeatureOutputDescriptor) o;
        return order == that.order
                && declarationIndex == that.declarationIndex
                && Objects.equals(featureName, that.featureName)
                && Objects.equals(storeName, that.storeName)
                && Objects.equals(sequenceMaxLength, that.sequenceMaxLength);
    }

    @Override
    public int hashCode() {
        return Objects.hash(featureName, storeName, order, declarationIndex, sequenceMaxLength);
    }

    @Override
    public String toString() {
        return "FeatureOutputDescriptor[featureName=" + featureName
                + ", storeName=" + storeName
                + ", order=" + order
                + ", declarationIndex=" + declarationIndex
                + ", sequenceMaxLength=" + sequenceMaxLength + "]";
    }

    private static String requireText(String value, String field) {
        Objects.requireNonNull(value, field);
        String result = value.trim();
        if (result.isEmpty()) throw new IllegalArgumentException(field + " must not be blank");
        return result;
    }
}
