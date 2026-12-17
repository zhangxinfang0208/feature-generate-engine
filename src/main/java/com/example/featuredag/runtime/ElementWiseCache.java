package com.example.featuredag.runtime;

import com.example.featuredag.operator.ElementFailure;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.physical.PhysicalNode;
import com.example.featuredag.physical.rewrite.ElementWisePlan.Stage;

import java.util.AbstractList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;

/** 按逻辑下标复用整个计算链的最终结果。与具体算子、计算内核和特征默认值无关。 */
final class ElementWiseCache {
    interface Evaluator {
        Object compute(Object value, int index);
    }

    private static final int DENSE_LIMIT = 4096;
    private static final Object NULL_VALUE = new Object();
    private final RuntimeCache cache;
    private final RuntimeNodeState state;
    private final List<String> slots;
    private final List<Stage> stages;
    private final CacheKind kind;
    private int group = -1;
    private Table table;
    private int total;
    private int computed;

    ElementWiseCache(PhysicalNode node, ExecutionContext context, RuntimeNodeState state,
            List<Stage> stages, CacheKind kind) {
        cache = context.runtimeCache();
        this.state = state;
        this.kind = kind;
        this.stages = stages;
        slots = node.inputSlots().subList(1, node.inputSlots().size());
    }

    private Table tableFor(int current, int size) {
        if (group != current) {
            Key key = new Key(current, slots, stages, kind);
            RuntimeCache.CacheLookup lookup = cache.lookup(kind, key, state);
            if (lookup.hit()) {
                table = (Table) lookup.value();
            } else {
                table = new Table(size);
                cache.put(kind, key, table, state);
            }
            group = current;
        }
        return table;
    }

    /** 切片已校验完整下标。先按原算子顺序，再按本行下标选择失败，不复用候选的 dft。 */
    Object select(int current, int size, List<?> indices, List<?> slice, Evaluator evaluator) {
        Table data = tableFor(current, size);
        Selection selection = new Selection(data, indices, kind);
        ElementFailure first = null;
        int firstIndex = -1;
        for (int i = 0; i < selection.size(); i++) {
            int pos = selection.position(i);
            total++;
            Object value = data.get(pos);
            if (value == null) {
                computed++;
                value = evaluator.compute(slice.get(i), i);
                data.set(pos, value == null ? NULL_VALUE : value);
            }
            if (value instanceof ElementFailure) {
                ElementFailure failure = (ElementFailure) value;
                if (first == null || failure.stage() < first.stage()) {
                    first = failure;
                    firstIndex = i;
                }
                if (first.stage() == 1) break;
            }
        }
        state.setDedupCounts(total, computed);
        if (first == null) return selection;
        // 错误消息中的下标属于当前切片。仅在报错位置发生变化时重定位该元素。
        if (first.index() >= 0 && first.index() != firstIndex) {
            return evaluator.compute(slice.get(firstIndex), firstIndex);
        }
        return first;
    }

    /** 当前请求组和物理源槽确定具体视图。只忽略筛选下标，计算链和所有共享参数都参与比较。 */
    private static final class Key {
        private final int group;
        private final List<String> slots;
        private final List<Stage> stages;
        private final CacheKind kind;

        Key(int group, List<String> slots, List<Stage> stages, CacheKind kind) {
            this.group = group;
            this.slots = slots;
            this.stages = stages;
            this.kind = kind;
        }
        @Override public int hashCode() {
            return 31 * (31 * (31 * group + slots.hashCode()) + stages.hashCode()) + kind.hashCode();
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Key)) return false;
            Key that = (Key) other;
            return group == that.group && kind == that.kind && slots.equals(that.slots) && stages.equals(that.stages);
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

    static final class Selection extends AbstractList<Object> implements RandomAccess {
        private final Table table;
        private final List<?> indices;
        private final CacheKind kind;

        Selection(Table table, List<?> indices, CacheKind kind) {
            this.table = table;
            this.indices = indices;
            this.kind = kind;
        }
        int position(int i) {
            return indices instanceof SequenceList.Positions
                    ? ((SequenceList.Positions) indices).positionAt(i) : ((Number) indices.get(i)).intValue();
        }
        @Override public int size() { return indices.size(); }
        @Override public Object get(int i) {
            Object value = table.get(position(i));
            return value == NULL_VALUE ? null : value;
        }

        CacheKind kind() { return kind; }
        boolean uses(Object positions) { return indices == positions; }
        String[] stringsFor(List<String> columns) { return table.stringsFor(columns); }
    }
}
