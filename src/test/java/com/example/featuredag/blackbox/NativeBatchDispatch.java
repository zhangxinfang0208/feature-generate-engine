package com.example.featuredag.blackbox;

import com.example.featuredag.operator.BatchColumn;
import com.example.featuredag.operator.BatchDomain;
import com.example.featuredag.operator.BatchKernelKind;
import com.example.featuredag.operator.BatchLayout;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.ListBatchColumn;
import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.RecoverableBatchOperatorKernel;
import com.example.featuredag.operator.builtin.AbstractBuiltinOperator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.util.Collections.*;
import static org.junit.Assert.*;

/** 从计划外独立检查注册表的两种分派。计数包装仅存在于测试私有的注册表。 */
final class NativeBatchDispatch {
    private NativeBatchDispatch() {}

    // 以实参表固定原生能力，注册退化时不能随注册表一起改变预期。
    static Map<String, List<Object>> examples() {
        Map<String, List<Object>> args = new LinkedHashMap<>();
        List<String> history = Arrays.asList("A", "B", "A");
        List<String> keys = singletonList("A");
        args.put("find_indices", Arrays.asList(history, "A"));
        args.put("find_indices_any", Arrays.asList(history, keys));
        args.put("intersection", Arrays.asList(keys, history));
        args.put("hit", Arrays.asList(singletonList(singletonMap("key", "A")), keys));
        args.put("count_distinct", singletonList(history));
        args.put("zip_concat", Arrays.asList(history, history));
        args.put("calc_delta_seq", Arrays.asList(Arrays.asList(1.0, 3.0), 5.0));
        args.put("to_int", singletonList("42"));
        args.put("to_bigint", singletonList("946684800123"));
        return args;
    }

    private static final class CountedKernel extends AbstractBuiltinOperator implements RecoverableBatchOperatorKernel {
        private final OperatorDefinition delegate;
        private int calls;

        CountedKernel(OperatorDefinition op) {
            super(op.name(), op.minArguments(), op.maxArguments(), op.deterministic(), op.supportsSequenceView());
            delegate = op;
        }

        @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
            return delegate.infer(inputs);
        }

        @Override public Object evaluate(List<Object> arguments) {
            throw new AssertionError(name() + " unexpectedly dispatched to Single");
        }

        @Override public BatchOperatorResult evaluateBatch(BatchOperatorCall call) {
            calls++;
            return ((RecoverableBatchOperatorKernel) delegate).evaluateBatch(call);
        }
    }

    static void verify(OperatorDefinition op, List<Object> arguments, BatchDomain domain) {
        boolean bound = domain == BatchDomain.ONLINE_CANDIDATE;
        String name = op.name();
        assertTrue(name, op instanceof RecoverableBatchOperatorKernel);
        CountedKernel counted = new CountedKernel(op);
        OperatorRegistry registry = new OperatorRegistry().register(counted);
        BatchLayout layout = new BatchLayout() {
            public BatchDomain domain() { return domain; }
            public int rowCount() { return 2; }
            public int groupIndexAt(int row) { return bound ? 0 : -1; }
            public int indexInGroupAt(int row) { return row; }
        };
        List<BatchColumn> columns = new ArrayList<>();
        for (Object arg : arguments) columns.add(new ListBatchColumn(nCopies(layout.rowCount(), arg)));
        BatchOperatorCall call = new BatchOperatorCall(layout, columns);
        BatchOperatorResult result = bound
                ? registry.bind(name, name, arguments.size(), BatchKernelKind.NATIVE).evaluateBatchRecovering(call)
                : registry.evaluateBatchRecovering(name, call, BatchKernelKind.NATIVE);
        assertEquals(name, 1, counted.calls);
        assertTrue(name + " " + result.rowFailures(), result.rowFailures().isEmpty());
        Object expected = op.evaluate(arguments);
        for (int row = 0; row < call.rowCount(); row++) assertEquals(name, expected, result.values().valueAt(row));
    }
}
