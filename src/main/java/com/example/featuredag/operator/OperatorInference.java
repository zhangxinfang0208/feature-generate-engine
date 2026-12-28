package com.example.featuredag.operator;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

public final class OperatorInference {
    private final DataType outputType;
    private final Set<EntityScope> entityScopes;
    private final ValueShape valueShape;

    public OperatorInference(
            DataType outputType,
            Set<EntityScope> entityScopes,
            ValueShape valueShape) {
        this.outputType = outputType;
        this.entityScopes = Collections.unmodifiableSet(new LinkedHashSet<EntityScope>(entityScopes));
        this.valueShape = valueShape;
    }

    public DataType outputType() {
        return outputType;
    }

    public Set<EntityScope> entityScopes() {
        return entityScopes;
    }

    public ValueShape valueShape() {
        return valueShape;
    }

    public DataType getOutputType() { return outputType; }
    public Set<EntityScope> getEntityScopes() { return entityScopes; }
    public ValueShape getValueShape() { return valueShape; }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof OperatorInference)) {
            return false;
        }
        OperatorInference that = (OperatorInference) other;
        return Objects.equals(outputType, that.outputType)
                && Objects.equals(entityScopes, that.entityScopes)
                && Objects.equals(valueShape, that.valueShape);
    }

    @Override
    public int hashCode() {
        return Objects.hash(outputType, entityScopes, valueShape);
    }

    @Override
    public String toString() {
        return "OperatorInference[outputType=" + outputType
                + ", entityScopes=" + entityScopes
                + ", valueShape=" + valueShape + "]";
    }
}
