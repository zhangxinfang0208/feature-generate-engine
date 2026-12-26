package com.example.featuredag.operator;

import java.util.Arrays;
import java.util.List;

/** 只属于一个节点的一次 Batch 调用。仅持有当前组的候选绑定和位置表。 */
public final class BatchPositionReuse {
    /** 单行路径和位置路径必须等价。仅允许确定、无副作用且与逻辑下标无关的计算。 */
    public interface Rows {
        Object evaluate(List<Object> row);
        PositionBuffer bindPositions(int size, int port, List<Object> row);
    }

    static BatchOperatorResult finish(BatchOperatorResultBuilder output, BatchPositionReuse reuse,
            long ordinaryVisits) {
        if (reuse == null) {
            return output.build(ordinaryVisits == 0 ? null : new PositionReuseStats(ordinaryVisits, 0, 0, 0, 0));
        }
        return output.build(reuse.stats(ordinaryVisits));
    }

    private static final int MAX_LENGTH = 4096;
    // 64 个位置以内用一个 long 表示已计算位置，可直接处理首行内的重复下标。
    private static final int SMALL_LENGTH = Long.SIZE;
    private final Rows operator;
    private final BatchLayout layout;
    private final List<BatchColumn> inputs;
    private final BatchOperatorResultBuilder output;
    private int group = -1;
    private Table table;
    private boolean confirmed;
    private Object[] pendingArgs;
    private SequenceList.Selection<?> pending;
    private List<?> pendingResult;
    private int pendingPort;
    private int pendingRow;
    private long[] seen;
    private long directVisits;
    private long rowHits;
    private int probeRow = -1;
    private boolean sparse;
    private long lookups;
    private long misses;
    private int tables;

    static PositionReusableOperator eligible(SingleOperatorKernel kernel) {
        if (!(kernel instanceof PositionReusableOperator)) return null;
        PositionReusableOperator op = (PositionReusableOperator) kernel;
        return op.granularity() == ComputationGranularity.ELEMENT_WISE
                && op.deterministic() && op.sideEffectFree() && op.supportsSequenceView() ? op : null;
    }

    // 标量和普通列表无需分配位置表上下文或查询分组。
    static boolean hasSlice(Object[] values) {
        for (Object value : values) {
            if (value instanceof SequenceList.Selection<?>) return true;
        }
        return false;
    }

    BatchPositionReuse(Rows operator, BatchOperatorCall call,
            BatchOperatorResultBuilder output) {
        this.output = output;
        this.operator = operator;
        this.layout = call.layout();
        this.inputs = call.arguments();
    }

    private PositionReuseStats stats(long ordinaryVisits) {
        long visits = ordinaryVisits + directVisits + lookups;
        if (visits == 0 && tables == 0) return null;
        return new PositionReuseStats(visits, lookups, lookups - misses, tables, rowHits);
    }

    Object evaluate(int row, List<Object> args, PositionReusableOperator scalar) {
        int port = selectionPort(scalar, args);
        if (port >= 0) {
            Object projected = tryProject(row, args, port);
            if (projected != null) return projected;
        }
        Object value = operator.evaluate(args);
        recordRow(row, args, port, value);
        return value;
    }

    private void recordRow(int row, List<Object> args, int port, Object value) {
        if (!(value instanceof List<?>)) return;
        List<?> result = (List<?>) value;
        int size = result.size();
        directVisits += size;
        if (probeRow != row) return;
        pendingArgs = binding(pendingArgs, args, port);
        pendingPort = port;
        pendingRow = row;
        pending = (SequenceList.Selection<?>) args.get(port);
        pendingResult = result;
    }

    private Object tryProject(int row, List<Object> args, int port) {
        int current = layout.groupIndexAt(row);
        if (current != group) {
            group = current;
            table = null;
            confirmed = false;
            sparse = false;
            forgetPending();
        }
        SequenceList.Selection<?> input = (SequenceList.Selection<?>) args.get(port);
        if (table != null && table.port == port
                && input.base() == table.source && !input.isEmpty()
                && sameParameters(table.parameters, args, port)) {
            List<?> result = table.project(input, args);
            if (!confirmed) {
                confirmed = true;
                forgetPending();
            }
            return result;
        }
        if (confirmed || input.isEmpty()) return null;
        int length = input.base().size();
        if (length > MAX_LENGTH) return null;
        boolean matches = pending != null && pendingPort == port
                && pending.base() == input.base() && sameParameters(pendingArgs, args, port);
        // 每组最多做一次切片长度检查。低密度时只复用完全相同的成功切片。
        if (sparse && length > SMALL_LENGTH) {
            return matches ? repeatPending(input) : null;
        }
        if (matches && overlaps(input, length)) {
            if (length > SMALL_LENGTH && !worthTable(row, port, input, length)) {
                sparse = true;
                return repeatPending(input);
            }
            Table promoted = new Table(port, input.base(), args);
            output.projectPrevious(pendingRow, promoted.seed(pending, pendingResult));
            table = promoted;
            tables++;
            confirmed = true;
            forgetPending();
            return table.project(input, args);
        }
        int offset = length / input.size();
        if (offset >= layout.rowCount() - row || layout.groupIndexAt(row + offset) != group) {
            forgetPending();
            return null;
        }
        if (table == null && length <= SMALL_LENGTH) {
            table = new Table(port, input.base(), args);
            tables++;
            forgetPending();
            return table.project(input, args);
        }
        // 行号限定后续反馈，失败后下一行不会意外复用本行参数。
        probeRow = row;
        return null;
    }

    private List<?> repeatPending(SequenceList.Selection<?> input) {
        if (!pending.sameIndices(input)) return null;
        directVisits += input.size();
        rowHits += input.size();
        return pendingResult;
    }

    // 只读取已生成的同源切片长度，累计超过底表长度即可停止。绑定和对齐仍需逐行检查。
    private boolean worthTable(int row, int port, SequenceList.Selection<?> input, int length) {
        long visits = (long) pending.size() + input.size();
        BatchColumn column = inputs.get(port);
        for (int i = row + 1; visits <= length && i < layout.rowCount()
                && layout.groupIndexAt(i) == group; i++) {
            visits += column.selectionSizeAt(i, input);
        }
        return visits > length;
    }

    private void forgetPending() {
        pending = null;
        pendingArgs = null;
        pendingResult = null;
    }

    private boolean overlaps(SequenceList.Selection<?> input, int length) {
        if (pending.baseIndex(0) == input.baseIndex(0)) return true;
        // 只查已校验的原位置，不读取底表。最多 4096 位，跨行复用临时位图。
        int words = (length + 63) >>> 6;
        if (seen == null || seen.length < words) seen = new long[words];
        else Arrays.fill(seen, 0, words, 0L);
        for (int i = 0; i < pending.size(); i++) {
            int pos = pending.baseIndex(i);
            seen[pos >>> 6] |= 1L << pos;
        }
        for (int i = 0; i < input.size(); i++) {
            int pos = input.baseIndex(i);
            if ((seen[pos >>> 6] & (1L << pos)) != 0L) return true;
        }
        return false;
    }

    private static Object[] binding(Object[] saved, List<Object> args, int port) {
        if (saved == null || saved.length != args.size()) saved = new Object[args.size()];
        for (int i = 0; i < saved.length; i++) {
            Object arg = args.get(i);
            saved[i] = i == port ? ((SequenceList<?>) arg).base() : arg;
        }
        return saved;
    }

    private static boolean sameParameters(Object[] parameters, List<Object> args, int port) {
        if (parameters.length != args.size()) return false;
        for (int i = 0; i < parameters.length; i++) {
            if (i == port) continue;
            Object a = parameters[i];
            Object b = args.get(i);
            if (a == b) continue;
            // 只有不可变的同类型装箱数值可按值匹配。保留有符号零及 NaN 的原始位。
            if (a instanceof Double && b instanceof Double) {
                if (Double.doubleToRawLongBits((Double) a) != Double.doubleToRawLongBits((Double) b)) return false;
            } else if (a instanceof Float && b instanceof Float) {
                if (Float.floatToRawIntBits((Float) a) != Float.floatToRawIntBits((Float) b)) return false;
            } else if (!(a instanceof Integer || a instanceof Long || a instanceof Short || a instanceof Byte)
                    || !a.equals(b)) return false;
        }
        return true;
    }

    @SuppressWarnings("deprecation")
    private static int selectionPort(PositionReusableOperator operator, List<Object> args) {
        int selected = -1;
        for (int i = 0; i < args.size(); i++) {
            ArgumentRole role = operator.argumentRole(i);
            if (role == ArgumentRole.SHARED) continue;
            if (role != ArgumentRole.ELEMENT) return -1;
            Object arg = args.get(i);
            if (!(arg instanceof List<?> || arg instanceof OperatorSequence)) continue;
            if (selected >= 0 || !(arg instanceof SequenceList.Selection<?>)
                    || !operator.supportsElementWiseInput(i)) return -1;
            selected = i;
        }
        return selected;
    }

    private final class Table {
        final int port;
        final SequenceList<?> source;
        final Object[] parameters;
        final PositionBuffer buffer;
        final long[] present;
        SequenceList.Selection<?> last;
        SequenceList<?> lastResult;

        Table(int port, SequenceList<?> source, List<Object> args) {
            this.port = port;
            this.source = source;
            parameters = binding(null, args, port);
            buffer = operator.bindPositions(source.size(), port, args);
            present = new long[(source.size() + 63) >>> 6];
        }

        SequenceList<?> seed(SequenceList.Selection<?> input, List<?> result) {
            for (int i = 0; i < input.size(); i++) {
                int pos = input.baseIndex(i);
                buffer.seed(pos, result.get(i));
                present[pos >>> 6] |= 1L << pos;
            }
            return remember(input);
        }

        List<?> project(SequenceList.Selection<?> input, List<Object> args) {
            if (last != null && last.sameIndices(input)) {
                lookups += input.size();
                return lastResult;
            }
            for (int i = 0; i < input.size(); i++) {
                int pos = input.baseIndex(i);
                lookups++;
                long bit = 1L << pos;
                if ((present[pos >>> 6] & bit) == 0L) {
                    misses++;
                    // 计算或读取失败不置位，后续行仍能按自己的切片下标报错。
                    buffer.compute(pos, args, i);
                    present[pos >>> 6] |= bit;
                }
            }
            return remember(input);
        }

        private SequenceList<?> remember(SequenceList.Selection<?> input) {
            last = input;
            lastResult = input.project(buffer.results);
            return lastResult;
        }
    }
}
