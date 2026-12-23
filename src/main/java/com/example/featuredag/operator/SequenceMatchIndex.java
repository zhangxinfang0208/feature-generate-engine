package com.example.featuredag.operator;

import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntFunction;

/**
 * 单次调用内的等值索引。值为正频次或“最后一个逻辑下标 + 1”，0 表示空槽，允许 null 键。
 * 位置模式按首次查询冻结下标列表，不向结果暴露索引数组。实例不跨批、组或视图复用。
 */
public final class SequenceMatchIndex {
    private static final int MAX_PROBES = 16;
    private static final int MAX_CAPACITY = 16384;

    private final Object[] keys;
    private final int[] values;
    private final int[] previous;
    private final List<?>[] results;
    private Map<Object, Integer> overflow;

    private SequenceMatchIndex(int size, boolean positions) {
        int capacity = MAX_PROBES;
        int required = Math.min(size, MAX_CAPACITY / 2) * 2;
        while (capacity < required) capacity <<= 1;
        if (size == 0) capacity = 0;
        keys = new Object[capacity];
        values = new int[capacity];
        previous = positions ? new int[size] : null;
        results = positions ? new List<?>[size] : null;
    }

    public static SequenceMatchIndex positions(int size, IntFunction<Object> elementAt) {
        return positions(size, elementAt, false);
    }

    /** 首次查询只允许提前索引字符串和 null，遇到外部对象即退回不依赖 hashCode 的扫描。 */
    public static SequenceMatchIndex tryStringPositions(int size, IntFunction<Object> elementAt) {
        return positions(size, elementAt, true);
    }

    private static SequenceMatchIndex positions(int size, IntFunction<Object> elementAt, boolean stringsOnly) {
        SequenceMatchIndex index = new SequenceMatchIndex(size, true);
        for (int i = 0; i < size; i++) {
            Object key = elementAt.apply(i);
            if (stringsOnly && key != null && !(key instanceof String)) return null;
            int slot = index.slot(key);
            index.previous[i] = index.read(slot, key);
            index.write(slot, key, i + 1);
        }
        return index;
    }

    public static SequenceMatchIndex counts(List<?> sequence, SequenceMatchMode mode) {
        Objects.requireNonNull(mode, "mode");
        SequenceMatchIndex index = new SequenceMatchIndex(sequence.size(), false);
        for (Object key : sequence) index.increment(key, mode);
        return index;
    }

    public static SequenceMatchIndex counts(int size, IntFunction<Object> elementAt, SequenceMatchMode mode) {
        Objects.requireNonNull(mode, "mode");
        SequenceMatchIndex index = new SequenceMatchIndex(size, false);
        for (int i = 0; i < size; i++) index.increment(elementAt.apply(i), mode);
        return index;
    }

    private void increment(Object key, SequenceMatchMode mode) {
        int slot = slot(key);
        write(slot, key, mode == SequenceMatchMode.PRESENCE ? 1 : read(slot, key) + 1);
    }

    public int count(Object key) {
        if (previous != null) throw new IllegalStateException("Expected a frequency index");
        return read(slot(key), key);
    }

    @SuppressWarnings("unchecked")
    public List<Integer> positionsOf(Object key) {
        if (previous == null) throw new IllegalStateException("Expected a position index");
        int tail = read(slot(key), key) - 1;
        if (tail < 0) return SequenceList.Positions.EMPTY;
        List<Integer> result = (List<Integer>) results[tail];
        if (result == null) {
            result = materialize(tail);
            results[tail] = result;
        }
        return result;
    }

    /** 多键查询按逻辑下标取并集。调用方在每行开始时清空位图，重复目标只遍历一次。 */
    public void markPositions(Object key, BitSet selected) {
        if (previous == null) throw new IllegalStateException("Expected a position index");
        int tail = read(slot(key), key) - 1;
        if (tail < 0 || selected.get(tail)) return;
        for (int i = tail; i >= 0; i = previous[i] - 1) selected.set(i);
    }

    private List<Integer> materialize(int tail) {
        int count = 1;
        for (int p = previous[tail]; p != 0; p = previous[p - 1]) count++;
        int[] ordered = new int[count];
        for (int p = tail + 1; p != 0; p = previous[p - 1]) ordered[--count] = p - 1;
        return new SequenceList.Positions(ordered);
    }

    private int slot(Object key) {
        if (keys.length == 0) return -1;
        // 连续数字字符串的低位高度相关。乘法混合后再折叠高位，避免线性探测聚成连续长段。
        int hash = Objects.hashCode(key) * 0x9E3779B9;
        int mask = keys.length - 1;
        int slot = (hash ^ (hash >>> 16)) & mask;
        // 只插入不删除，探测链中的空位可安全终止查询。长碰撞链交给标准散列表。
        for (int i = 0; i < MAX_PROBES; i++) {
            if (values[slot] == 0 || Objects.equals(key, keys[slot])) return slot;
            slot = (slot + 1) & mask;
        }
        return -1;
    }

    private int read(int slot, Object key) {
        if (slot >= 0) return values[slot];
        return overflow == null ? 0 : overflow.getOrDefault(key, 0);
    }

    private void write(int slot, Object key, int value) {
        if (slot >= 0) {
            if (values[slot] == 0) keys[slot] = key;
            values[slot] = value;
        } else {
            if (overflow == null) overflow = new HashMap<Object, Integer>();
            overflow.put(key, value);
        }
    }
}
