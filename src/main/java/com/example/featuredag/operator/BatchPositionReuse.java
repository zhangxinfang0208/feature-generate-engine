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

    /** 原生内核传入已校验、规范化的参数。前 columns 个端口必须按相同下标对齐。 */
    public static BatchPositionReuse forNative(BatchOperatorCall call, BatchOperatorResultBuilder output,
            boolean enabled, Rows rows) {
        if (!enabled || call.rowCount() < 2 || call.layout().domain() != BatchDomain.ONLINE_CANDIDATE) {
            return null;
        }
        return new BatchPositionReuse(rows, call, output);
    }

    private static boolean aligned(List<Object> row, int columns) {
        if (!(row.get(0) instanceof SequenceList.Selection<?>)) return false;
        SequenceList.Selection<?> first = (SequenceList.Selection<?>) row.get(0);
        if (first.isEmpty()) return false;
        for (int i = 1; i < columns; i++) {
            Object arg = row.get(i);
            if (!(arg instanceof SequenceList.Selection<?>)
                    || !first.sameIndices((SequenceList.Selection<?>) arg)) return false;
        }
        return true;
    }

    public static BatchOperatorResult finish(BatchOperatorResultBuilder output, BatchPositionReuse reuse) {
        return finish(output, reuse, 0L);
    }

    static BatchOperatorResult finish(BatchOperatorResultBuilder output, BatchPositionReuse reuse,
            long ordinaryVisits) {
        if (reuse == null) {
            return output.build(ordinaryVisits == 0 ? null : new PositionReuseStats(ordinaryVisits, 0, 0, 0, 0));
        }
        return output.build(reuse.stats(ordinaryVisits));
    }

    private static final int MAX_LENGTH = 4096;
    // 交替标签的相邻切片可能完全不相交。最多观察 8 个成功行，只保留引用，避免随候选数增长。
    private static final int MAX_PROBE_ROWS = 8;
    private static final class Probe {
        final int row;
        final SequenceList.Selection<?> input;
        final List<?> result;
        final Probe previous;
        final int count;

        Probe(int row, SequenceList.Selection<?> input, List<?> result, Probe previous) {
            this.row = row;
            this.input = input;
            this.result = result;
            this.previous = previous;
            this.count = previous == null ? 1 : previous.count + 1;
        }
    }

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
    private Probe pending;
    private boolean appendProbe;
    private int pendingPort;
    private int pendingColumns;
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
            Object projected = tryProject(row, args, port, 0);
            if (projected != null) return projected;
        }
        Object value = operator.evaluate(args);
        recordRow(row, args, port, 0, value, false);
        return value;
    }

    /**
     * 未命中时始终交还原生内核。探测行也必须经过原有的整行缓存。
     * 得到成功结果后由调用方通过 recordNativeRow 反馈，不缓存失败行。
     */
    public List<?> tryAligned(int row, List<Object> args, int columns) {
        if (columns < 1 || columns > args.size() || !aligned(args, columns)) return null;
        return tryProject(row, args, 0, columns);
    }

    /** 短表的首次成功投影还可能被另一绑定替换。原生内核需同时保留这一行，避免 A、B、B、A 重算。 */
    public boolean isProvisional(List<?> result) {
        return !confirmed && table != null && table.lastResult == result;
    }

    /** 仅当当前行是探测行时才读取规范化参数。其余回退行只统计实际返回的元素数。 */
    public void recordNativeRow(int row, List<Object> args, int columns, Object value, boolean cached) {
        recordRow(row, args, 0, columns, value, cached);
    }

    private void recordRow(int row, List<Object> args, int port, int columns, Object value, boolean cached) {
        if (!(value instanceof List<?>)) return;
        List<?> result = (List<?>) value;
        int size = result.size();
        directVisits += size;
        if (cached) rowHits += size;
        if (probeRow != row) return;
        pendingArgs = binding(pendingArgs, args, port, columns);
        pendingPort = port;
        pendingColumns = columns;
        pending = new Probe(row, (SequenceList.Selection<?>) args.get(port), result,
                appendProbe ? pending : null);
    }

    private List<?> tryProject(int row, List<Object> args, int port, int columns) {
        int current = layout.groupIndexAt(row);
        if (current != group) {
            group = current;
            table = null;
            confirmed = false;
            sparse = false;
            forgetPending();
        }
        SequenceList.Selection<?> input = (SequenceList.Selection<?>) args.get(port);
        if (table != null && table.port == port && table.columns == columns
                && input.base() == table.source && !input.isEmpty()
                && sameParameters(table.parameters, args, port, columns)) {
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
        boolean matches = pending != null && pendingPort == port && pendingColumns == columns
                && pending.input.base() == input.base() && sameParameters(pendingArgs, args, port, columns);
        // 每组最多做一次切片长度检查。低密度时只复用完全相同的成功切片。
        if (sparse && length > SMALL_LENGTH) {
            return matches ? repeatPending(input) : null;
        }
        if (matches && overlaps(input, length)) {
            if (length > SMALL_LENGTH && !worthTable(row, port, input, length)) {
                sparse = true;
                return repeatPending(input);
            }
            Table promoted = new Table(port, input.base(), args, columns);
            // 仅成功、同绑定、位置互不相交的行进入探测链。迁移旧结果，不重新读取输入。
            for (Probe probe = pending; probe != null; probe = probe.previous) {
                SequenceList<?> projection = promoted.seed(probe.input, probe.result);
                output.projectPrevious(probe.row, projection);
                if (pending.count > 1 && projection instanceof SequenceList.StringProjection) {
                    promoted.keepSeed((SequenceList.StringProjection) projection, probe.count, pending.count);
                }
            }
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
            table = new Table(port, input.base(), args, columns);
            tables++;
            forgetPending();
            return table.project(input, args);
        }
        // 行号限定后续反馈，失败后下一行不会意外复用本行参数。
        appendProbe = matches && length > SMALL_LENGTH && pending.count < MAX_PROBE_ROWS;
        probeRow = row;
        return null;
    }

    private List<?> repeatPending(SequenceList.Selection<?> input) {
        // 同一绑定的探测行最多 8 个。稀疏路径只接受完整下标一致的结果。
        for (Probe probe = pending; probe != null; probe = probe.previous) {
            if (probe.input.sameIndices(input)) {
                directVisits += input.size();
                rowHits += input.size();
                return probe.result;
            }
        }
        return null;
    }

    // 只读取已生成的同源切片长度，累计超过底表长度即可停止。绑定和对齐仍需逐行检查。
    private boolean worthTable(int row, int port, SequenceList.Selection<?> input, int length) {
        long visits = (long) pending.input.size() + input.size();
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
    }

    private boolean overlaps(SequenceList.Selection<?> input, int length) {
        if (pending.input.baseIndex(0) == input.baseIndex(0)) return true;
        // 只查已校验的原位置，不读取底表。最多 4096 位，跨行复用临时位图。
        int words = (length + 63) >>> 6;
        if (seen == null || seen.length < words) seen = new long[words];
        // 前一轮已经写入了更早探测行的位置。换绑定或达到探测上限后从头标记。
        else if (pending.previous == null) Arrays.fill(seen, 0, words, 0L);
        for (int i = 0; i < pending.input.size(); i++) {
            int pos = pending.input.baseIndex(i);
            seen[pos >>> 6] |= 1L << pos;
        }
        for (int i = 0; i < input.size(); i++) {
            int pos = input.baseIndex(i);
            if ((seen[pos >>> 6] & (1L << pos)) != 0L) return true;
        }
        return false;
    }

    private static Object[] binding(Object[] saved, List<Object> args, int port, int columns) {
        if (saved == null || saved.length != args.size()) saved = new Object[args.size()];
        for (int i = 0; i < saved.length; i++) {
            Object arg = args.get(i);
            saved[i] = i == port || i < columns ? ((SequenceList<?>) arg).base() : arg;
        }
        return saved;
    }

    private static boolean sameParameters(Object[] parameters, List<Object> args, int port, int columns) {
        if (parameters.length != args.size()) return false;
        for (int i = 0; i < parameters.length; i++) {
            if (i == port) continue;
            Object a = parameters[i];
            Object b = args.get(i);
            if (i < columns) {
                if (a != ((SequenceList<?>) b).base()) return false;
                continue;
            }
            if (a == b) continue;
            if (columns > 0 && a instanceof String && a.equals(b)) continue;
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
        final int columns;
        final SequenceList<?> source;
        final Object[] parameters;
        final PositionBuffer buffer;
        final long[] present;
        SequenceList.Selection<?> last;
        SequenceList<?> lastResult;
        // 只记建表时已经产出的 ZIP 投影。不持有探测行的输入、原结果或额外的下标副本。
        SequenceList.StringProjection[] zipSeeds;

        void keepSeed(SequenceList.StringProjection projection, int count, int total) {
            if (zipSeeds == null) zipSeeds = new SequenceList.StringProjection[total];
            zipSeeds[count - 1] = projection;
        }

        Table(int port, SequenceList<?> source, List<Object> args, int columns) {
            this.port = port;
            this.columns = columns;
            this.source = source;
            parameters = binding(null, args, port, columns);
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
            if (zipSeeds != null) {
                // 进入本表前已核对各列底表、完整对齐关系和分隔符。
                for (SequenceList.StringProjection projection : zipSeeds) {
                    if (projection.sameIndices(input)) {
                        lookups += input.size();
                        last = input;
                        lastResult = projection;
                        return projection;
                    }
                }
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
            lastResult = buffer.project(input);
            return lastResult;
        }
    }
}
