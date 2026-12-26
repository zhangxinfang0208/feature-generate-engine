package com.example.featuredag.operator;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;
import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;

/**
 * 引擎的只读列表。快照可以长期保存，借用列表及其切片仅在本次同步调用期间有效。
 * 冻结的是元素引用和顺序，允许 null，不改变元素本身的语义。
 */
public abstract class SequenceList<E> extends AbstractList<E> implements RandomAccess {
    private SequenceList() {}

    @Override protected final void removeRange(int from, int to) {
        throw new UnsupportedOperationException("read-only sequence");
    }

    @SuppressWarnings("unchecked")
    public static <T> SequenceList<T> copyOf(List<? extends T> values) {
        // 快照边界必须同时识别借用底表和从它派生的切片。
        if (values instanceof SequenceList<?>) {
            SequenceList<T> sequence = (SequenceList<T>) values;
            if (!(sequence.base() instanceof Borrowed<?>)) return sequence;
        }
        return new Snapshot<T>(values.toArray());
    }

    /** 仅用于同步执行。调用方保证列表稳定，非随机访问列表先快照以避免逐下标读取退化。 */
    @SuppressWarnings("unchecked")
    public static <T> SequenceList<T> borrowed(List<? extends T> values) {
        if (values instanceof SequenceList<?>) return (SequenceList<T>) values;
        if (!(values instanceof RandomAccess)) return copyOf(values);
        return new Borrowed<T>(values);
    }

    private static final class Borrowed<T> extends SequenceList<T> {
        private final List<? extends T> source;

        Borrowed(List<? extends T> source) { this.source = source; }
        @Override public int size() { return source.size(); }
        @Override public T get(int index) { return source.get(index); }
    }

    private static final class Snapshot<T> extends SequenceList<T> {
        private final Object[] elements;

        Snapshot(Object[] elements) { this.elements = elements; }
        @Override public int size() { return elements.length; }
        @SuppressWarnings("unchecked")
        @Override public T get(int index) { return (T) elements[index]; }
    }

    /** 匹配索引或有序交集交付独占的升序下标数组，不持有源数据或整张索引。 */
    public static final class Positions extends SequenceList<Integer> {
        private final int[] indices;

        static final Positions EMPTY = new Positions(new int[0]);
        Positions(int[] indices) { this.indices = indices; }

        /** 按逻辑下标单遍收集，外部无法传入未经验证的下标数组。 */
        public static Positions matching(int size, IntPredicate match) {
            Builder hits = new Builder(size);
            for (int i = 0; i < size; i++) {
                if (match.test(i)) hits.add(i);
            }
            return hits.build();
        }

        /** 仅在包内构建非负、严格递增的逻辑下标。 */
        static final class Builder {
            // 稀疏命中时只预留少量位置，后续容量不超过输入给出的上界。
            private static final int INITIAL_CAPACITY = 8;
            private final int limit;
            private int[] hits;
            private int count;

            Builder(int limit) { this.limit = limit; }

            void add(int position) {
                if (hits == null) {
                    hits = new int[Math.min(limit, INITIAL_CAPACITY)];
                } else if (count == hits.length) {
                    hits = Arrays.copyOf(hits, count + Math.min(count, limit - count));
                }
                hits[count++] = position;
            }

            Positions build() {
                if (hits == null) return EMPTY;
                return new Positions(count == hits.length ? hits : Arrays.copyOf(hits, count));
            }
        }

        @Override public int size() { return indices.length; }
        public int positionAt(int index) { return indices[index]; }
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

    /** 原语结果底表的已发布位置只写一次，未计算位置不能通过投影访问。 */
    static final class DoubleBase extends SequenceList<Double> {
        final double[] values;
        DoubleBase(int size) { values = new double[size]; }
        @Override public int size() { return values.length; }
        @Override public Double get(int index) { return values[index]; }
    }

    static final class LongBase extends SequenceList<Long> {
        final long[] values;
        LongBase(int size) { values = new long[size]; }
        @Override public int size() { return values.length; }
        @Override public Long get(int index) { return values[index]; }
    }

    /** 只比较切片底表身份并读取下标数组长度，不访问任何历史元素。 */
    public static int sharedSelectionSize(Object value, Object reference) {
        if (!(value instanceof Selection<?>) || !(reference instanceof Selection<?>)) return 0;
        Selection<?> slice = (Selection<?>) value;
        return slice.source == ((Selection<?>) reference).source ? slice.size() : 0;
    }

    public static boolean hasDoubles(Object input) {
        return input instanceof Selection<?> && ((Selection<?>) input).source instanceof DoubleBase;
    }

    public static boolean hasLongs(Object input) {
        return input instanceof Selection<?> && ((Selection<?>) input).source instanceof LongBase;
    }

    public static double doubleAt(Object input, int index) {
        Selection<?> slice = (Selection<?>) input;
        return ((DoubleBase) slice.source).values[slice.indices[index]];
    }

    public static long longAt(Object input, int index) {
        Selection<?> slice = (Selection<?>) input;
        return ((LongBase) slice.source).values[slice.indices[index]];
    }

    /**
     * 只由字符串结果缓冲区创建。已发布位置不再改写，所有候选共用同一投影时只复制一次。
     * 快照仅保留所需前缀，不向调用方泄漏底表、下标或借用视图。
     */
    public static final class StringProjection extends Selection<String> {
        private volatile StringSequence snapshot;

        private StringProjection(SequenceList<String> source, int[] indices) {
            super(source, indices);
        }

        public StringSequence snapshot(int limit) {
            int length = Math.min(limit, size());
            StringSequence result = snapshot;
            if (result == null || result.size() != length) {
                result = new StringSequence(length, this::get);
                snapshot = result;
            }
            return result;
        }
    }

    /** 由同一绑定内的切片构造。只比较不可变下标，不能触发 List 对历史元素的读取。 */
    static final class IndexKey {
        private final int[] indices;

        private IndexKey(int[] indices) { this.indices = indices; }

        @Override public int hashCode() { return Arrays.hashCode(indices); }

        @Override public boolean equals(Object other) {
            return other instanceof IndexKey && Arrays.equals(indices, ((IndexKey) other).indices);
        }
    }

    /** 多次切片只保留一层逻辑下标到原始底表的映射。 */
    static class Selection<T> extends SequenceList<T> implements OperatorSequence {
        private final SequenceList<T> source;
        private final int[] indices;

        private Selection(SequenceList<T> source, int[] indices) {
            this.source = source;
            this.indices = indices;
        }

        /** 逐元素结果沿用已校验的下标，不复制下标，也不保留原始借用列。 */
        <R> SequenceList<R> project(SequenceList<R> results) {
            return new Selection<R>(results, indices);
        }

        StringProjection projectStrings(SequenceList<String> results) {
            return new StringProjection(results, indices);
        }

        /** 调用方已校验底表身份。只有逻辑顺序、长度和重复次数均一致才能共享整行。 */
        boolean sameIndices(Selection<?> other) {
            return Arrays.equals(indices, other.indices);
        }

        IndexKey indexKey() { return new IndexKey(indices); }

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
