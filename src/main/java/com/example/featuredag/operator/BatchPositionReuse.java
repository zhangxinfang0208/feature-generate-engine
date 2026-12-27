package com.example.featuredag.operator;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 只属于一个节点的一次 Batch 调用。仅持有当前组的候选绑定和位置表。 */
public final class BatchPositionReuse {
    /** 原生内核显式声明的不可变参数键。equals 必须覆盖所有影响结果的配置。 */
    public interface ValueParameter {}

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

    // 同一绑定只追加非空、成功、与已有位置不相交的行。每行至少贡献一个新位置，
    // 因此探测行数自然受底表长度限制，无需按固定候选数重置。
    private static final class Probe {
        final int row;
        final SequenceList.Selection<?> input;
        final List<?> result;
        final Probe previous;
        final long visits;
        final int count;

        Probe(int row, SequenceList.Selection<?> input, List<?> result, Probe previous) {
            this.row = row;
            this.input = input;
            this.result = result;
            this.previous = previous;
            this.visits = (previous == null ? 0L : previous.visits) + input.size();
            this.count = (previous == null ? 0 : previous.count) + 1;
        }
    }

    // 64 个位置以内用一个 long 表示已计算位置，可直接处理首行内的重复下标。
    private static final int SMALL_LENGTH = Long.SIZE;
    // 稀疏模式下少量映射直接扫描探测链，避免分配哈希表与反复计算整段下标哈希。
    private static final int SPARSE_INLINE = 8;
    private final Rows operator;
    private final BatchLayout layout;
    private final List<BatchColumn> inputs;
    private final BatchOperatorResultBuilder output;
    private int group = -1;
    private Table table;
    private boolean confirmed;
    private Object[] pendingArgs;
    private Probe pending;
    private Map<SequenceList.IndexKey, List<?>> sparseRows;
    private boolean appendProbe;
    private int pendingPort;
    private int pendingColumns;
    private long[] seen;
    private long directVisits;
    private long rowHits;
    private int probeRow = -1;
    private int groupStart = -1;
    // -1 表示尚未进入稀疏模式。按下标总数限制缓存，包含已成功的探测行。
    private int sparseRemaining = -1;
    private int sparseMissRow = -1;
    private long lookups;
    private long misses;
    private int tables;

    static boolean supportsReuse(OperatorDefinition operator) {
        return operator.deterministic() && operator.sideEffectFree() && operator.supportsSequenceView();
    }

    static PositionReusableOperator eligible(SingleOperatorKernel kernel) {
        if (!(kernel instanceof PositionReusableOperator)) return null;
        PositionReusableOperator op = (PositionReusableOperator) kernel;
        return op.granularity() == ComputationGranularity.ELEMENT_WISE && supportsReuse(op) ? op : null;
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
        // 只在普通内核成功返回后登记。行号确保上一行失败不会误存下一行的结果。
        if (row == sparseMissRow) {
            SequenceList.Selection<?> input = (SequenceList.Selection<?>) args.get(port);
            rememberSparse(row, input, result);
            sparseRemaining -= input.size();
            return;
        }
        if (probeRow != row) return;
        if (!appendProbe) {
            pendingArgs = binding(pendingArgs, args, port, columns);
            pendingPort = port;
            pendingColumns = columns;
            sparseRows = null;
        }
        pending = new Probe(row, (SequenceList.Selection<?>) args.get(port), result,
                appendProbe ? pending : null);
    }

    private List<?> tryProject(int row, List<Object> args, int port, int columns) {
        int current = layout.groupIndexAt(row);
        if (current != group) {
            group = current;
            table = null;
            confirmed = false;
            groupStart = -1;
            sparseRemaining = -1;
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
        if (sparseRemaining >= 0 && length > SMALL_LENGTH) {
            return matches ? reuseSparse(row, input) : null;
        }
        if (matches && overlaps(input, length)) {
            if (length > SMALL_LENGTH && !worthTable(row, port, input, length)) {
                sparseRemaining = length - (int) pending.visits;
                return reuseSparse(row, input);
            }
            Table promoted = new Table(port, input.base(), args, columns);
            // 将已成功的各行一起迁移，下游节点仍能识别统一的结果底表。
            for (Probe probe = pending; probe != null; probe = probe.previous) {
                output.projectPrevious(probe.row, promoted.seed(probe.input, probe.result));
            }
            table = promoted;
            tables++;
            confirmed = true;
            forgetPending();
            return table.project(input, args);
        }
        if (!matches && !canProbe(row, length, input.size())) {
            forgetPending();
            return null;
        }
        if (table == null && length <= SMALL_LENGTH) {
            table = new Table(port, input.base(), args, columns);
            tables++;
            forgetPending();
            return table.project(input, args);
        }
        // 成功回调才追加。读失败、换组和参数切换不会把未知结果写入位置表。
        appendProbe = matches && length > SMALL_LENGTH;
        probeRow = row;
        return null;
    }

    private boolean canProbe(int row, int length, int width) {
        int offset = length / width;
        if (offset >= layout.rowCount()) return false;
        // 长历史按整组估算，避免前置空行让相同的命中集中在组尾时无法复用。
        // 缺失短路可能压缩了行号，不能用原候选下标反推组首。每组最多回看一次布局。
        if (length > SMALL_LENGTH) {
            if (groupStart < 0) {
                groupStart = row;
                while (groupStart > 0 && layout.groupIndexAt(groupStart - 1) == group) groupStart--;
            }
            row = groupStart;
        }
        return offset < layout.rowCount() - row && layout.groupIndexAt(row + offset) == group;
    }

    private List<?> reuseSparse(int row, SequenceList.Selection<?> input) {
        List<?> result;
        // 优先比对探测链头部，命中直接复用（不触发建表或查表）；未命中再查哈希或扫描剩余链。
        if (pending.input.sameIndices(input)) {
            result = pending.result;
        } else if (sparseRows != null) {
            result = sparseRows.get(input.indexKey());
        } else if (pending.count > SPARSE_INLINE) {
            sparseRows = indexProbes();
            result = sparseRows.get(input.indexKey());
        } else {
            result = findPending(pending.previous, input);
        }
        if (result == null) {
            if (input.size() <= sparseRemaining) sparseMissRow = row;
            return null;
        }
        directVisits += input.size();
        rowHits += input.size();
        return result;
    }

    private static List<?> findPending(Probe probe, SequenceList.Selection<?> input) {
        for (; probe != null; probe = probe.previous) {
            if (probe.input.sameIndices(input)) return probe.result;
        }
        return null;
    }

    private void rememberSparse(int row, SequenceList.Selection<?> input, List<?> result) {
        if (sparseRows == null) {
            if (pending.count < SPARSE_INLINE) {
                pending = new Probe(row, input, result, pending);
                return;
            }
            sparseRows = indexProbes();
        }
        sparseRows.put(input.indexKey(), result);
    }

    private Map<SequenceList.IndexKey, List<?>> indexProbes() {
        Map<SequenceList.IndexKey, List<?>> index = new HashMap<SequenceList.IndexKey, List<?>>();
        for (Probe probe = pending; probe != null; probe = probe.previous) {
            index.put(probe.input.indexKey(), probe.result);
        }
        return index;
    }

    // 只读取已生成的同源切片长度，累计超过底表长度即可停止。绑定和对齐仍需逐行检查。
    private boolean worthTable(int row, int port, SequenceList.Selection<?> input, int length) {
        long visits = pending.visits + input.size();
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
        sparseRows = null;
        sparseMissRow = -1;
    }

    private boolean overlaps(SequenceList.Selection<?> input, int length) {
        if (pending.input.baseIndex(0) == input.baseIndex(0)) return true;
        // 只查已校验的原位置，不读取底表。最多 4096 位，跨行复用临时位图。
        int words = (length + 63) >>> 6;
        if (seen == null || seen.length < words) seen = new long[words];
        // 前一轮已经写入了更早探测行的位置。换绑定或换组后从头标记。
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
            if (columns > 0 && (a instanceof String || a instanceof ValueParameter) && a.equals(b)) continue;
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

    /** 同一绑定内只保存成功投影。少量映射直接比较下标，超过小数组容量时迁入哈希表。 */
    private static final class ZipProjections {
        private static final int INLINE = 4;
        private final int limit;
        private SequenceList.StringProjection[] small;
        private int count;
        private Map<SequenceList.IndexKey, SequenceList.StringProjection> index;

        ZipProjections(int limit, SequenceList.StringProjection first) {
            this.limit = limit;
            small = new SequenceList.StringProjection[Math.min(INLINE, limit)];
            small[count++] = first;
        }

        SequenceList.StringProjection find(SequenceList.Selection<?> input) {
            if (index != null) return index.get(input.indexKey());
            for (int i = 0; i < count; i++) {
                if (small[i].sameIndices(input)) return small[i];
            }
            return null;
        }

        void add(SequenceList.StringProjection result) {
            // 限制乱序、重复下标的组合数量。索引满后仍可复用位置表中的字符串。
            if (count >= limit) return;
            if (index == null && count == small.length) {
                index = new HashMap<SequenceList.IndexKey, SequenceList.StringProjection>();
                for (SequenceList.StringProjection row : small) index.put(row.indexKey(), row);
                small = null;
            }
            if (index == null) small[count] = result;
            else index.put(result.indexKey(), result);
            count++;
        }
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
        // 索引只属于当前绑定。键仅持有不可变下标，值仅持有已计算的字符串投影。
        ZipProjections zipRows;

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
            if (zipRows != null) {
                SequenceList.StringProjection projection = zipRows.find(input);
                if (projection != null) {
                    lookups += input.size();
                    last = input;
                    lastResult = projection;
                    return projection;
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
            SequenceList<?> result = buffer.project(input);
            // 首次出现第二种映射时才分配索引。建表前后都走这里，失败行不会进入索引。
            if (result instanceof SequenceList.StringProjection && lastResult != null) {
                if (zipRows == null) {
                    zipRows = new ZipProjections(source.size(), (SequenceList.StringProjection) lastResult);
                }
                zipRows.add((SequenceList.StringProjection) result);
            }
            last = input;
            lastResult = result;
            return result;
        }
    }
}
