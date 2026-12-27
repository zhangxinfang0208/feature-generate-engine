package com.example.featuredag.runtime;

import com.example.featuredag.definition.ValueShape;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

/**
 * 候选向量值句柄：一个元素对应一个候选（item），
 * 在线推理时算子按候选下标逐元素求值（见 DagRuntime.vectorizedApply）。
 */
public final class CandidateVectorValue implements ValueHandle {
    private final List<Object> values;

    public CandidateVectorValue(List<Object> values) {
        // C9：仅复用独占的只读解码列和引擎内部结果。普通外部列表仍防御复制。
        if (values instanceof OwnedValues) {
            OwnedValues owned = (OwnedValues) values;
            // 标记仅用于向构造器移交所有权。读取时直接使用原有只读列。
            this.values = Collections.unmodifiableList(owned.values);
        } else if (values instanceof DecodedCandidateColumn) {
            this.values = values;
        } else {
            this.values = Collections.unmodifiableList(new ArrayList<Object>(values));
        }
    }

    /** 仅接收引擎独占或内核已冻结的结果。链表仍转成可随机访问的快照。 */
    static CandidateVectorValue owned(List<Object> values) {
        return new CandidateVectorValue(values instanceof RandomAccess ? new OwnedValues(values) : values);
    }

    private static final class OwnedValues extends AbstractList<Object> {
        private final List<Object> values;

        OwnedValues(List<Object> values) { this.values = values; }
        @Override public int size() { return values.size(); }
        @Override public Object get(int index) { return values.get(index); }
    }

    public List<Object> values() { return values; }
    public List<Object> getValues() { return values; }
    @Override public ValueShape shape() { return ValueShape.CANDIDATE_VECTOR; }
    @Override public Object raw() { return values; }
    public int size() { return values.size(); }
    public Object valueAt(int index) { return values.get(index); }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof CandidateVectorValue)) return false;
        CandidateVectorValue other = (CandidateVectorValue) obj;
        return Objects.equals(values, other.values);
    }

    @Override
    public int hashCode() {
        return Objects.hash(values);
    }

    @Override
    public String toString() {
        return "CandidateVectorValue[values=" + values + "]";
    }
}
