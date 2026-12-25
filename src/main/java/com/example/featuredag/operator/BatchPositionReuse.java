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
        return new BatchPositionReuse(rows, call.layout(), output);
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
        return output.build(reuse == null ? null : reuse.stats());
    }

    private static final int MAX_LENGTH = 4096;
    // 64 个位置以内用一个 long 表示已计算位置，可直接处理首行内的重复下标。
    private static final int SMALL_LENGTH = Long.SIZE;
    private final Rows operator;
    private final BatchLayout layout;
    private final BatchOperatorResultBuilder output;
    private int group = -1;
    private Table table;
    private boolean confirmed;
    private Object[] pendingArgs;
    private SequenceList.Selection<?> pending;
    private List<?> pendingResult;
    private int pendingPort;
    private int pendingColumns;
    private int pendingRow;
    private long[] seen;
    private long directVisits;
    private long lookups;
    private long misses;
    private int tables;

    static PositionReusableOperator eligible(SingleOperatorKernel kernel) {
        if (!(kernel instanceof PositionReusableOperator)) return null;
        PositionReusableOperator op = (PositionReusableOperator) kernel;
        return op.granularity() == ComputationGranularity.ELEMENT_WISE
                && op.deterministic() && op.sideEffectFree() && op.supportsSequenceView() ? op : null;
    }

    // 标量、普通列表、空切片等常见输入无需分配位置表上下文或查询分组。
    static boolean hasSlice(Object[] values) {
        for (Object value : values) {
            if (value instanceof SequenceList.Selection<?>) return true;
        }
        return false;
    }

    BatchPositionReuse(Rows operator, BatchLayout layout,
            BatchOperatorResultBuilder output) {
        this.output = output;
        this.operator = operator;
        this.layout = layout;
    }

    PositionReuseStats stats() {
        if (directVisits == 0 && tables == 0) return null;
        return new PositionReuseStats(directVisits + lookups, lookups, lookups - misses, tables);
    }

    Object evaluate(int row, List<Object> args, PositionReusableOperator scalar) {
        int port = selectionPort(scalar, args);
        if (port < 0) return operator.evaluate(args);
        return evaluate(row, args, port, 0);
    }

    /** 只有内部切片才可复用。返回 null 让原生内核保留原有的整行缓存及失败处理。 */
    public Object tryAligned(int row, List<Object> args, int columns) {
        if (columns < 1 || columns > args.size() || !aligned(args, columns)) return null;
        SequenceList.Selection<?> first = (SequenceList.Selection<?>) args.get(0);
        int length = first.base().size();
        // 极稀疏或超长历史不绕过原生内核的整行缓存。已建的表仍可服务后续窄行。
        if (length > MAX_LENGTH || (table == null && pending == null
                && length / first.size() >= layout.rowCount() - row)) return null;
        return evaluate(row, args, 0, columns);
    }

    private Object evaluate(int row, List<Object> args, int port, int columns) {
        int current = layout.groupIndexAt(row);
        if (current != group) {
            group = current;
            table = null;
            confirmed = false;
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
        int length = input.base().size();
        if (confirmed || length > MAX_LENGTH || input.isEmpty()) return single(args, input);

        // 长历史只在同一绑定再次访问已计算位置时建表。短历史首行若为特例，
        // 也允许后来连续命中的绑定替换一次，避免首行锁死整组。
        if (pending != null && pendingPort == port && pendingColumns == columns
                && pending.base() == input.base()
                && sameParameters(pendingArgs, args, port, columns) && overlaps(input, length)) {
            Table promoted = new Table(port, input.base(), args, columns);
            // 探测行也返回同一底表的投影，避免下游每增加一个节点就多计算一整行。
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
            return single(args, input);
        }
        if (table == null && length <= SMALL_LENGTH) {
            table = new Table(port, input.base(), args, columns);
            tables++;
            forgetPending();
            return table.project(input, args);
        }

        // 不预读后续行。只保留上一条成功的候选切片，未命中不分配整张位置表。
        Object result = single(args, input);
        if (result instanceof List<?>) {
            pendingArgs = binding(pendingArgs, args, port, columns);
            pendingPort = port;
            pendingColumns = columns;
            pendingRow = row;
            pending = input;
            pendingResult = (List<?>) result;
        }
        return result;
    }

    private Object single(List<Object> args, SequenceList.Selection<?> input) {
        Object value = operator.evaluate(args);
        directVisits += input.size();
        return value;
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
