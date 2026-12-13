package com.example.featuredag.runtime;

import com.example.featuredag.definition.ValueShape;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.RandomAccess;

/**
 * 候选向量值句柄：一个元素对应一个候选（item），
 * 在线推理时算子按候选下标逐元素求值（见 DagRuntime.vectorizedApply）。
 */
public record CandidateVectorValue(List<Object> values) implements ValueHandle {
    public CandidateVectorValue {
        // C9：仅复用独占的只读解码列和引擎内部结果。普通外部列表仍防御复制。
        if (values instanceof OwnedValues owned) {
            // 标记仅用于向 record 构造器移交所有权。读取时直接使用原有只读列。
            values = Collections.unmodifiableList(owned.values);
        } else if (!(values instanceof DecodedCandidateColumn)) {
            values = Collections.unmodifiableList(new ArrayList<>(values));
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

    @Override public ValueShape shape() { return ValueShape.CANDIDATE_VECTOR; }
    @Override public Object raw() { return values; }
    public int size() { return values.size(); }
    public Object valueAt(int index) { return values.get(index); }
}
