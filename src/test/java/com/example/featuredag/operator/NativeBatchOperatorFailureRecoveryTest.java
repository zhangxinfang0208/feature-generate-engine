package com.example.featuredag.operator;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.internal.Jdk8Compat;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public final class NativeBatchOperatorFailureRecoveryTest {
    @Test
    public void recoveryRoutingUsesOnlyCapableNativeKernels() {
        OperatorRegistry registry = OperatorRegistry.standard();
        for (String operatorName : Arrays.asList(
                "find_indices", "find_indices_any", "count_distinct",
                "zip_concat", "calc_delta_seq")) {
            assertEquals(BatchKernelKind.NATIVE, registry.recoveringBatchKernelKind(operatorName));
        }

        registry.register(new LegacyNativeOperator());
        assertEquals(BatchKernelKind.NATIVE, registry.batchKernelKind("legacy_native"));
        assertEquals(
                BatchKernelKind.SCALAR_ADAPTER,
                registry.recoveringBatchKernelKind("legacy_native"));
    }

    @Test
    public void findIndicesIsolatesInvalidSequenceRow() {
        assertRecoveredRows(
                "find_indices",
                batchCall(
                        Arrays.<Object>asList(Jdk8Compat.listOf("a", "b", "a"), "invalid", Jdk8Compat.listOf("c")),
                        Arrays.<Object>asList("a", "a", "c")),
                Jdk8Compat.listOf(0, 2),
                Jdk8Compat.listOf(0));
    }

    @Test
    public void countDistinctIsolatesInvalidSequenceRow() {
        assertRecoveredRows(
                "count_distinct",
                batchCall(Arrays.<Object>asList(Jdk8Compat.listOf("a", "a"), 7, Jdk8Compat.listOf("c", "d"))),
                Integer.valueOf(1),
                Integer.valueOf(2));
    }

    @Test
    public void zipConcatIsolatesUnequalLengthRow() {
        assertRecoveredRows(
                "zip_concat",
                batchCall(
                        Arrays.<Object>asList(Jdk8Compat.listOf("a"), Jdk8Compat.listOf("bad"), Jdk8Compat.listOf("c")),
                        Arrays.<Object>asList(Jdk8Compat.listOf("1"), Jdk8Compat.listOf("x", "y"), Jdk8Compat.listOf("3"))),
                Jdk8Compat.listOf("a#1"),
                Jdk8Compat.listOf("c#3"));
    }

    @Test
    public void zipCacheDistinguishesDelimiterAndSequenceCountInOneGroup() {
        List<Object> left = Arrays.<Object>asList(null, 2.0);
        List<Object> right = Jdk8Compat.<Object>listOf("x", "y");
        List<Object> third = Jdk8Compat.<Object>listOf("end", "END");
        List<Object> delimiters = Arrays.<Object>asList(Jdk8Compat.mapOf("delimiter", "|"), third, Jdk8Compat.mapOf(),
                Jdk8Compat.mapOf("delimiter", "|"), null);
        BatchOperatorCall call = batchCall(Collections.<Object>nCopies(5, left),
                Collections.<Object>nCopies(5, right), delimiters);
        BatchOperatorResult result = OperatorRegistry.standard().evaluateBatchRecovering("zip_concat", call, BatchKernelKind.NATIVE);
        assertEquals(Jdk8Compat.listOf("null|x", "2.0|y"), result.values().valueAt(0));
        assertEquals(Jdk8Compat.listOf("null#x#end", "2.0#y#END"), result.values().valueAt(1));
        assertEquals(Jdk8Compat.listOf("null#x", "2.0#y"), result.values().valueAt(2));
        assertSame(result.values().valueAt(0), result.values().valueAt(3));
        assertEquals(Jdk8Compat.setOf(4), result.rowFailures().keySet());
    }

    @Test
    public void calculateDeltaSequenceIsolatesNonFiniteBaseRow() {
        assertRecoveredRows(
                "calc_delta_seq",
                batchCall(
                        Arrays.<Object>asList(Jdk8Compat.listOf(2.0, 5.0), Jdk8Compat.listOf(1.0), Jdk8Compat.listOf(10.0, 8.0)),
                        Arrays.<Object>asList(10.0, Double.NaN, 5.0)),
                Jdk8Compat.listOf(8.0, 5.0),
                Jdk8Compat.listOf(-5.0, -3.0));
    }

    private static void assertRecoveredRows(
            String operatorName,
            BatchOperatorCall call,
            Object firstValue,
            Object thirdValue) {
        OperatorRegistry registry = OperatorRegistry.standard();
        assertTrue(registry.require(operatorName) instanceof RecoverableBatchOperatorKernel);

        BatchOperatorResult result = registry.evaluateBatchRecovering(
                operatorName,
                call,
                BatchKernelKind.NATIVE);

        assertEquals(firstValue, result.values().valueAt(0));
        assertNull(result.values().valueAt(1));
        assertEquals(thirdValue, result.values().valueAt(2));
        assertEquals(Jdk8Compat.setOf(1), result.rowFailures().keySet());
        assertTrue(result.rowFailures().get(1) instanceof IllegalArgumentException);
    }

    @SafeVarargs
    private static BatchOperatorCall batchCall(List<Object>... arguments) {
        List<BatchColumn> columns = new java.util.ArrayList<BatchColumn>(arguments.length);
        for (List<Object> argument : arguments) {
            columns.add(new ListBatchColumn(argument));
        }
        return new BatchOperatorCall(
                new FixedBatchLayout(BatchDomain.OFFLINE_ROW, arguments[0].size()),
                columns);
    }

    private static final class FixedBatchLayout implements BatchLayout {
        private final BatchDomain domain;
        private final int rowCount;

        private FixedBatchLayout(BatchDomain domain, int rowCount) {
            this.domain = domain;
            this.rowCount = rowCount;
        }

        @Override
        public BatchDomain domain() {
            return domain;
        }

        @Override
        public int rowCount() {
            return rowCount;
        }

        @Override
        public int groupIndexAt(int rowIndex) {
            return -1;
        }

        @Override
        public int indexInGroupAt(int rowIndex) {
            return rowIndex;
        }
    }

    private static final class LegacyNativeOperator
            implements OperatorDefinition, BatchOperatorKernel {
        @Override
        public String name() {
            return "legacy_native";
        }

        @Override
        public int minArguments() {
            return 1;
        }

        @Override
        public int maxArguments() {
            return 1;
        }

        @Override
        public boolean deterministic() {
            return true;
        }

        @Override
        public boolean supportsSequenceView() {
            return false;
        }

        @Override
        public OperatorInference infer(List<OperatorInputMetadata> inputs) {
            return new OperatorInference(DataType.STRING, Jdk8Compat.setOf(EntityScope.USER), ValueShape.SCALAR);
        }

        @Override
        public Object evaluate(List<Object> arguments) {
            return arguments.get(0);
        }

        @Override
        public BatchOperatorResult evaluateBatch(BatchOperatorCall call) {
            return new BatchOperatorResult(call.arguments().get(0));
        }
    }
}
