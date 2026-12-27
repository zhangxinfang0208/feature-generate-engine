package com.example.featuredag.runtime;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.operator.StringSequence;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class ExternalValueMaterializer {
    public Object materialize(ValueHandle handle) {
        Objects.requireNonNull(handle, "handle");
        if (handle instanceof SequenceValue) return materializeSequence((SequenceValue) handle);
        if (handle instanceof ListSequenceValue) {
            return materializeList(((ListSequenceValue) handle).values(), Integer.MAX_VALUE);
        }
        if (handle instanceof ScalarValue) return materializeRaw(((ScalarValue) handle).value());
        if (handle instanceof CandidateVectorValue) {
            return materializeList(((CandidateVectorValue) handle).values(), Integer.MAX_VALUE);
        }
        if (handle instanceof OfflineBatchValue) {
            return materializeList(((OfflineBatchValue) handle).values(), Integer.MAX_VALUE);
        }
        if (handle instanceof RequestBatchValue) {
            return materializeList(((RequestBatchValue) handle).values(), Integer.MAX_VALUE);
        }
        if (handle instanceof CandidateBatchValue) {
            return materializeList(((CandidateBatchValue) handle).values(), Integer.MAX_VALUE);
        }
        throw new IllegalArgumentException(
                "Unsupported public output handle: " + handle.getClass().getName());
    }

    public Object materializeRaw(Object value) {
        if (value instanceof ValueHandle) return materialize((ValueHandle) value);
        if (value instanceof Map<?, ?>) {
            Map<?, ?> map = (Map<?, ?>) value;
            Map<Object, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(entry.getKey(), materializeRaw(entry.getValue()));
            }
            return Collections.unmodifiableMap(result);
        }
        if (value instanceof List<?>) {
            return materializeList((List<?>) value, Integer.MAX_VALUE);
        }
        return value;
    }

    /**
     * 公共输出边界只物化顶层序列前缀（C1/C6）；保留元素内部的 Map/List 仍完整递归物化。
     * 独占的最终生产者可提前限制字符串物化，供其他节点读取的中间值和嵌套序列始终完整。
     */
    public Object materializeRaw(Object value, int maxSequenceLength) {
        if (maxSequenceLength < 0) {
            throw new IllegalArgumentException("maxSequenceLength must not be negative");
        }
        if (value instanceof SequenceValue) {
            SequenceValue sequence = (SequenceValue) value;
            return materializeSequence(sequence, Math.min(sequence.size(), maxSequenceLength));
        }
        if (value instanceof ScalarValue) {
            return materializeRaw(((ScalarValue) value).value(), maxSequenceLength);
        }
        if (value instanceof ListSequenceValue) {
            return materializeList(((ListSequenceValue) value).values(), maxSequenceLength);
        }
        if (value instanceof CandidateVectorValue) {
            return materializeList(((CandidateVectorValue) value).values(), maxSequenceLength);
        }
        if (value instanceof OfflineBatchValue) {
            return materializeList(((OfflineBatchValue) value).values(), maxSequenceLength);
        }
        if (value instanceof RequestBatchValue) {
            return materializeList(((RequestBatchValue) value).values(), maxSequenceLength);
        }
        if (value instanceof CandidateBatchValue) {
            return materializeList(((CandidateBatchValue) value).values(), maxSequenceLength);
        }
        if (value instanceof List<?>) return materializeList((List<?>) value, maxSequenceLength);
        return materializeRaw(value);
    }

    private List<?> materializeList(List<?> values, int maxLength) {
        int size = Math.min(values.size(), maxLength);
        if (values instanceof SequenceList.StringProjection) {
            return ((SequenceList.StringProjection) values).snapshot(size);
        }
        // 只复用持有独立数组、元素不可变的完整结果。借用视图、截断和嵌套值仍走物化。
        if ((values instanceof SequenceList.Positions || values instanceof StringSequence)
                && size == values.size()) return values;
        if (size == 1) return Collections.singletonList(materializeRaw(Jdk8Compat.first(values)));
        List<Object> result = new ArrayList<>(size);
        Iterator<?> iterator = values.iterator();
        for (int index = 0; index < size; index++) {
            result.add(materializeRaw(iterator.next()));
        }
        return Collections.unmodifiableList(result);
    }

    private List<Map<String, Object>> materializeSequence(SequenceValue sequence) {
        return materializeSequence(sequence, sequence.size());
    }

    private List<Map<String, Object>> materializeSequence(SequenceValue sequence, int size) {
        List<Map<String, Object>> events = new ArrayList<>(size);
        for (int index = 0; index < size; index++) {
            // 事件行在 SequenceBlock 构造时已防御拷贝并不可变化，直接透传属性全集（兼容超集契约）。
            events.add(sequence.baseBlock().rowAtBaseIndex(sequence.baseIndexAt(index)));
        }
        return Collections.unmodifiableList(events);
    }
}
