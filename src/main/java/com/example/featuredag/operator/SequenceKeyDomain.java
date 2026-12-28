package com.example.featuredag.operator;

import com.example.featuredag.internal.Jdk8Compat;

import java.util.Objects;

/** 序列字段的稳定语义标识；物理索引实现通过该标识在运行时注册表中解析。 */
public final class SequenceKeyDomain {
    private final String value;

    public SequenceKeyDomain(String value) {
        Objects.requireNonNull(value, "value");
        if (Jdk8Compat.isBlank(value)) {
            throw new IllegalArgumentException("value must not be blank");
        }
        this.value = value;
    }

    public String value() {
        return value;
    }

    public String getValue() { return value; }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof SequenceKeyDomain)) {
            return false;
        }
        SequenceKeyDomain that = (SequenceKeyDomain) other;
        return Objects.equals(value, that.value);
    }

    @Override
    public int hashCode() {
        return Objects.hash(value);
    }

    @Override
    public String toString() {
        return "SequenceKeyDomain[value=" + value + "]";
    }
}
