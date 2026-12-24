package com.example.featuredag.operator;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** 只属于一次逐行适配调用。每组最多为一套输入绑定分配位置表。 */
final class BatchPositionReuse {
    private static final int MAX_LENGTH = 4096;
    private final PositionReusableOperator operator;
    private final BatchLayout layout;
    private int group = -1;
    private Table table;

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

    BatchPositionReuse(PositionReusableOperator operator, BatchLayout layout) {
        this.operator = operator;
        this.layout = layout;
    }

    Object evaluate(int row, List<Object> args) {
        int current = layout.groupIndexAt(row);
        if (current != group) {
            group = current;
            table = null;
        }
        if (table != null) {
            // 参数或底表频繁变化时不反复建表。只在原绑定再次出现时复用。
            Object input = args.get(table.port);
            if (input instanceof SequenceList.Selection<?> && table.sameParameters(args)) {
                SequenceList.Selection<?> slice = (SequenceList.Selection<?>) input;
                if (slice.base() == table.source && !slice.isEmpty()) return table.project(slice);
            }
            return operator.evaluate(args);
        }
        int port = selectionPort(args);
        if (port < 0) return operator.evaluate(args);
        SequenceList.Selection<?> input = (SequenceList.Selection<?>) args.get(port);
        int length = input.base().size();
        if (length > MAX_LENGTH || input.isEmpty()) return operator.evaluate(args);
        // 以当前行宽估计本组剩余访问量。未超过底表长度时不建表，不提前读取后续行的参数。
        int offset = length / input.size();
        if (offset >= layout.rowCount() - row || layout.groupIndexAt(row + offset) != group) {
            return operator.evaluate(args);
        }
        table = new Table(operator, port, input.base(), args);
        return table.project(input);
    }

    @SuppressWarnings("deprecation")
    private int selectionPort(List<Object> args) {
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

    private static final class Table {
        final int port;
        final SequenceList<?> source;
        final Object[] parameters;
        final ElementKernel kernel;
        final Object[] values;
        final boolean[] present;
        final SequenceList<Object> results;

        Table(PositionReusableOperator op, int port, SequenceList<?> source, List<Object> args) {
            this.port = port;
            this.source = source;
            parameters = args.toArray();
            parameters[port] = Collections.emptyList();
            kernel = op.bindElement(port, Arrays.asList(parameters.clone()));
            values = new Object[source.size()];
            present = new boolean[values.length];
            results = SequenceList.borrowed(Arrays.asList(values));
        }

        boolean sameParameters(List<Object> args) {
            for (int i = 0; i < parameters.length; i++) {
                if (i != port && parameters[i] != args.get(i)) return false;
            }
            return true;
        }

        List<?> project(SequenceList.Selection<?> input) {
            for (int i = 0; i < input.size(); i++) {
                int pos = input.baseIndex(i);
                if (!present[pos]) {
                    // 失败不写表，下一行仍以自己的局部下标报告错误。成功的 null 也能复用。
                    values[pos] = kernel.applyAt(input, i);
                    present[pos] = true;
                }
            }
            return input.project(results);
        }
    }
}
