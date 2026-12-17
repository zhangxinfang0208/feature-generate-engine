package com.example.featuredag.runtime;

import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.operator.StringSequence;
import com.example.featuredag.operator.builtin.TimeBucketKernel;
import com.example.featuredag.operator.builtin.TimeBucketKernel.Failure;
import com.example.featuredag.physical.PhysicalNode;

import java.util.AbstractList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;

/** 每次执行一个物理节点创建一次。表位于当前 ExecutionContext，同组的不同筛选条件可以共用。 */
final class TimeBucketRows {
    private static final int DENSE_LIMIT = 4096;
    private final RuntimeCache cache;
    private final RuntimeNodeState state;
    private final List<String> slots;
    private final TimeBucketKernel kernel;
    private int group = -1;
    private Table table;
    private int total;
    private int computed;

    TimeBucketRows(PhysicalNode node, ExecutionContext context, RuntimeNodeState state, TimeBucketKernel kernel) {
        this.cache = context.runtimeCache();
        this.state = state;
        this.kernel = kernel;
        // 仅下标槽随筛选条件变化。时间列、时钟、加数、对数底、上限和可选配置全部参与键比较。
        this.slots = node.inputSlots().subList(1, node.inputSlots().size());
    }

    private Table tableFor(int current, int size) {
        if (group != current) {
            Key key = new Key(current, slots);
            RuntimeCache.CacheLookup lookup = cache.lookup(CacheKind.TIME_BUCKET, key, state);
            if (lookup.hit()) {
                table = (Table) lookup.value();
            } else {
                table = new Table(size);
                cache.put(CacheKind.TIME_BUCKET, key, table, state);
            }
            group = current;
        }
        return table;
    }

    /** 先由 slice 完成全量边界检查。只计算命中位置，失败优先级先按原算子阶段，再按行内下标。 */
    Object select(int current, List<?> times, List<?> indices, List<?> slice, Object clock) {
        double base = kernel.baseTime(clock);
        if (slice.isEmpty()) return Collections.emptyList();
        Table data = tableFor(current, times.size());
        Selection selection = new Selection(data, indices);
        Failure first = null;
        for (int i = 0; i < indices.size(); i++) {
            int pos = selection.position(i);
            total++;
            Object value = data.get(pos);
            if (value == null) {
                computed++;
                value = kernel.bucket(slice.get(i), base, i);
                data.set(pos, value);
            }
            if (value instanceof Failure) {
                Failure failure = (Failure) value;
                if (first == null || failure.stage() < first.stage()) first = failure;
                if (first.stage() == 1) {
                    // delta 的错误文本包含切片内下标。仅下标不同时重新定位这个坏元素。
                    if (first.needsLocalIndex(i)) first = (Failure) kernel.bucket(slice.get(i), base, i);
                    break;
                }
            }
        }
        state.setDedupCounts(total, computed);
        return first == null ? selection : first;
    }

    private static final class Key {
        private final int group;
        private final List<String> slots;

        Key(int group, List<String> slots) { this.group = group; this.slots = slots; }
        @Override public int hashCode() { return 31 * group + slots.hashCode(); }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Key)) return false;
            Key that = (Key) other;
            return group == that.group && slots.equals(that.slots);
        }
    }

    private static final class Table {
        final Object[] dense;
        final Map<Integer, Object> sparse;
        Map<List<String>, String[]> strings;

        Table(int size) {
            dense = size <= DENSE_LIMIT ? new Object[size] : null;
            sparse = dense == null ? new HashMap<Integer, Object>() : null;
        }
        Object get(int pos) { return dense == null ? sparse.get(pos) : dense[pos]; }
        void set(int pos, Object value) {
            if (dense == null) sparse.put(pos, value);
            else dense[pos] = value;
        }
        String[] stringsFor(List<String> columns) {
            if (dense == null) return null;
            if (strings == null) strings = new HashMap<List<String>, String[]>();
            String[] values = strings.get(columns);
            if (values == null) {
                values = new String[dense.length];
                strings.put(columns, values);
            }
            return values;
        }
    }

    static final class Selection extends AbstractList<Long> implements RandomAccess {
        private final Table table;
        private final List<?> indices;

        Selection(Table table, List<?> indices) { this.table = table; this.indices = indices; }
        private int position(int i) {
            return indices instanceof SequenceList.Positions
                    ? ((SequenceList.Positions) indices).positionAt(i) : ((Number) indices.get(i)).intValue();
        }
        @Override public int size() { return indices.size(); }
        @Override public Long get(int i) { return (Long) table.get(position(i)); }

        /** 仅用于两列共享字符串和分桶使用同一组下标的默认 ZIP。尾部仍需验证，不能掩盖非法元素。 */
        List<String> zip(List<String> columns, Object positions, List<?> first, List<?> second, int limit) {
            if (indices != positions || first.size() != size() || second.size() != size()) return null;
            for (int i = 0; i < size(); i++) {
                Object a = first.get(i);
                Object b = second.get(i);
                if ((a != null && !(a instanceof String)) || (b != null && !(b instanceof String))) return null;
            }
            String[] memo = table.stringsFor(columns);
            return new StringSequence(Math.min(size(), limit), i -> {
                int pos = position(i);
                if (memo != null && memo[pos] != null) return memo[pos];
                String result = first.get(i) + "#" + second.get(i) + "#" + get(i).longValue();
                if (memo != null) memo[pos] = result;
                return result;
            });
        }
    }
}
