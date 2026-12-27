package com.example.featuredag.operator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** 支持 null 元素的不可变对象列。 */
public final class ListBatchColumn implements BatchColumn {
    private final List<Object> values;
    private final PositionReuseStats positionReuseStats;

    public ListBatchColumn(List<?> values) {
        this(new ArrayList<Object>(Objects.requireNonNull(values, "values")), null);
    }

    private ListBatchColumn(List<Object> ownedValues, PositionReuseStats stats) {
        this.values = Collections.unmodifiableList(ownedValues);
        this.positionReuseStats = stats;
    }

    /**
     * 包内信任构造：跳过防御拷贝。调用方必须保证传入的列表是刚构建、后续不再持有
     * 可变引用的独占列表；公开构造器仍保留拷贝语义，对外不可变契约不变。
     */
    public static ListBatchColumn owned(List<Object> values) {
        return owned(values, null);
    }

    static ListBatchColumn owned(List<Object> values, PositionReuseStats stats) {
        return new ListBatchColumn(Objects.requireNonNull(values, "values"), stats);
    }

    PositionReuseStats positionReuseStats() {
        return positionReuseStats;
    }

    public List<Object> values() {
        return values;
    }

    @Override
    public int size() {
        return values.size();
    }

    @Override
    public int selectionSizeAt(int rowIndex, Object reference) {
        return SequenceList.sharedSelectionSize(values.get(rowIndex), reference);
    }

    @Override
    public Object valueAt(int rowIndex) {
        return values.get(rowIndex);
    }
}
