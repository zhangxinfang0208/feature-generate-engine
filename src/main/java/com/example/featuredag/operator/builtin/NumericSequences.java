package com.example.featuredag.operator.builtin;

import java.io.Serializable;
import java.util.AbstractList;
import java.util.RandomAccess;

/**
 * 内置算子的只读原生结果。构造方移交本次求值独占的数组，此后不再修改。
 * 不持有输入视图、算子或请求上下文，仅经普通 List 接口读取时装箱。
 */
final class NumericSequences {
    private NumericSequences() {}

    static final class Doubles extends AbstractList<Double>
            implements DoubleSequence, RandomAccess, Serializable {
        private static final long serialVersionUID = 1L;
        private final double[] values;

        Doubles(double[] values) { this.values = values; }

        @Override public int size() { return values.length; }
        @Override public double doubleAt(int index) { return values[index]; }
        @Override public Double get(int index) { return Double.valueOf(doubleAt(index)); }
    }

    static final class Longs extends AbstractList<Long> implements RandomAccess, Serializable {
        private static final long serialVersionUID = 1L;
        private final long[] values;

        Longs(long[] values) { this.values = values; }

        @Override public int size() { return values.length; }
        long longAt(int index) { return values[index]; }
        @Override public Long get(int index) { return Long.valueOf(longAt(index)); }
    }
}
