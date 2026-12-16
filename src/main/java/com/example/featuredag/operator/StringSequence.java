package com.example.featuredag.operator;

import java.io.Serializable;
import java.util.AbstractList;
import java.util.RandomAccess;
import java.util.function.IntFunction;

/**
 * 仅包含不可变字符串的独立快照。构造时按下标立即求值，不保留回调或外部数组。
 * 对外只提供只读 List，完整输出可直接复用，截断输出仍需脱离原数组。
 */
public final class StringSequence extends AbstractList<String> implements RandomAccess, Serializable {
    private static final long serialVersionUID = 1L;
    private final String[] values;

    public StringSequence(int size, IntFunction<String> generator) {
        values = new String[size];
        for (int index = 0; index < size; index++) {
            values[index] = generator.apply(index);
        }
    }

    @Override public int size() { return values.length; }
    @Override public String get(int index) { return values[index]; }
}
