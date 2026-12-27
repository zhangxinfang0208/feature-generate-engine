package com.example.featuredag.runtime;

import com.example.featuredag.definition.ValueShape;

import java.util.Objects;

/** 标量值句柄：包装单个普通对象（Number/String/Boolean/Map 等）。 */
public final class ScalarValue implements ValueHandle {
    private final Object value;

    public ScalarValue(Object value) {
        this.value = value;
    }

    public Object value() { return value; }
    public Object getValue() { return value; }
    @Override public ValueShape shape() { return ValueShape.SCALAR; }
    @Override public Object raw() { return value; }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof ScalarValue)) return false;
        ScalarValue other = (ScalarValue) obj;
        return Objects.equals(value, other.value);
    }

    @Override
    public int hashCode() {
        return Objects.hash(value);
    }

    @Override
    public String toString() {
        return "ScalarValue[value=" + value + "]";
    }
}
