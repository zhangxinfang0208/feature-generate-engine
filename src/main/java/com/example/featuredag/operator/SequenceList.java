package com.example.featuredag.operator;

import java.util.AbstractList;
import java.util.List;
import java.util.RandomAccess;
import java.util.function.IntUnaryOperator;

/**
 * 引擎持有的只读列表。仅本类能创建实现，外部只读包装仍需快照。
 * 冻结的是元素引用和顺序，允许 null，不改变元素本身的语义。
 */
public abstract class SequenceList<E> extends AbstractList<E> implements RandomAccess {
    private SequenceList() {}

    @Override protected final void removeRange(int from, int to) {
        throw new UnsupportedOperationException("read-only sequence");
    }

    @SuppressWarnings("unchecked")
    public static <T> SequenceList<T> copyOf(List<? extends T> values) {
        if (values instanceof SequenceList<?>) return (SequenceList<T>) values;
        return new Snapshot<T>(values.toArray());
    }

    private static final class Snapshot<T> extends SequenceList<T> {
        private final Object[] elements;

        Snapshot(Object[] elements) { this.elements = elements; }
        @Override public int size() { return elements.length; }
        @SuppressWarnings("unchecked")
        @Override public T get(int index) { return (T) elements[index]; }
    }

    /** 仅由匹配索引交付独占的升序下标数组，不持有源数据或整张索引。 */
    public static final class Positions extends SequenceList<Integer> {
        private final int[] indices;

        Positions(int[] indices) { this.indices = indices; }
        @Override public int size() { return indices.length; }
        @Override public Integer get(int index) { return indices[index]; }
    }

    /**
     * 仅匹配索引产出的非负升序下标可通过末项一次性证明全部合法。
     * 其余下标必须逐项立即校验，含下游可能永远不会读取的后缀。
     */
    public final SequenceList<E> select(Object positions, int count, IntUnaryOperator checkedIndex) {
        if (!(this instanceof Selection<?>) && positions instanceof Positions) {
            int[] indices = ((Positions) positions).indices;
            if (indices.length == count && count > 0 && indices[count - 1] < size()) {
                return new Selection<E>(this, indices);
            }
        }
        int[] indices = new int[count];
        for (int p = 0; p < count; p++) {
            int index = checkedIndex.applyAsInt(p);
            indices[p] = baseIndex(index);
        }
        return new Selection<E>(base(), indices);
    }

    SequenceList<E> base() { return this; }
    int baseIndex(int index) {
        if (index < 0 || index >= size()) throw new IndexOutOfBoundsException(String.valueOf(index));
        return index;
    }

    /** 多次切片只保留一层逻辑下标到原始快照的映射。 */
    private static final class Selection<T> extends SequenceList<T> implements OperatorSequence {
        private final SequenceList<T> source;
        private final int[] indices;

        Selection(SequenceList<T> source, int[] indices) {
            this.source = source;
            this.indices = indices;
        }

        @Override SequenceList<T> base() { return source; }
        @Override int baseIndex(int index) { return indices[index]; }
        @Override public int size() { return indices.length; }
        @Override public T get(int index) { return source.get(indices[index]); }
        @Override public T elementAt(int index) { return get(index); }
        @Override public OperatorSequence filterByColumn(String column, Object value) {
            throw new UnsupportedOperationException("Only event sequences have columns");
        }
    }
}
