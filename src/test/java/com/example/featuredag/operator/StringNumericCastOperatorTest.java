package com.example.featuredag.operator;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.internal.Jdk8Compat;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 数字字符串通过 to_int / to_bigint 显式转换的推断、求值、异常与 Batch 测试。 */
public final class StringNumericCastOperatorTest {
    @Test
    public void inferenceAcceptsStringScalarAndSequence() {
        OperatorRegistry registry = OperatorRegistry.standard();

        OperatorInference scalar = registry.infer(
                "to_bigint",
                Jdk8Compat.<OperatorInputMetadata>listOf(new TestInput(DataType.STRING, ValueShape.SCALAR)));
        assertEquals(DataType.BIGINT, scalar.outputType());
        assertEquals(ValueShape.SCALAR, scalar.valueShape());

        OperatorInference sequence = registry.infer(
                "to_int",
                Jdk8Compat.<OperatorInputMetadata>listOf(new TestInput(DataType.STRING, ValueShape.SEQUENCE)));
        assertEquals(DataType.INT, sequence.outputType());
        assertEquals(ValueShape.SEQUENCE, sequence.valueShape());
    }

    @Test
    public void evaluationParsesDecimalStringsWithoutLosingBigintPrecision() {
        OperatorRegistry registry = OperatorRegistry.standard();

        assertEquals(Integer.valueOf(3), registry.evaluate("to_int", Jdk8Compat.<Object>listOf("3.7")));
        assertEquals(Integer.valueOf(-3), registry.evaluate("to_int", Jdk8Compat.<Object>listOf(" -3.7 ")));
        assertEquals(
                Long.valueOf(9007199254740993L),
                registry.evaluate("to_bigint", Jdk8Compat.<Object>listOf("9007199254740993")));
        assertEquals(
                Arrays.asList(1, -2),
                registry.evaluate("to_int", Jdk8Compat.<Object>listOf(Arrays.asList("1.9", "-2.8"))));
    }

    @Test
    public void rejectsBlankInvalidAndOverflowingStrings() {
        OperatorRegistry registry = OperatorRegistry.standard();

        assertThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate("to_int", Jdk8Compat.<Object>listOf("   ")));
        assertThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate("to_bigint", Jdk8Compat.<Object>listOf("not-a-number")));
        IllegalArgumentException overflow = assertThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate("to_bigint", Jdk8Compat.<Object>listOf("9223372036854775808")));
        assertTrue(overflow.getMessage().contains("overflow"));
    }

    @Test
    public void batchUsesScalarAdapterAndReportsInvalidRow() {
        OperatorRegistry registry = OperatorRegistry.standard();
        BatchOperatorCall valid = new BatchOperatorCall(
                new FixedBatchLayout(2),
                Jdk8Compat.<BatchColumn>listOf(new ListBatchColumn(Jdk8Compat.listOf("3.7", "5"))));

        BatchOperatorResult result = registry.evaluateBatch(
                "to_int", valid, BatchKernelKind.SCALAR_ADAPTER);
        assertEquals(Integer.valueOf(3), result.values().valueAt(0));
        assertEquals(Integer.valueOf(5), result.values().valueAt(1));

        BatchOperatorCall invalid = new BatchOperatorCall(
                new FixedBatchLayout(2),
                Jdk8Compat.<BatchColumn>listOf(new ListBatchColumn(Jdk8Compat.listOf("3", "invalid"))));
        BatchOperatorEvaluationException failure = assertThrows(
                BatchOperatorEvaluationException.class,
                () -> registry.evaluateBatch(
                        "to_bigint", invalid, BatchKernelKind.SCALAR_ADAPTER));
        assertEquals(1, failure.rowIndex());
    }

    private static final class TestInput implements OperatorInputMetadata {
        private final DataType outputType;
        private final ValueShape valueShape;

        private TestInput(DataType outputType, ValueShape valueShape) {
            this.outputType = outputType;
            this.valueShape = valueShape;
        }

        @Override
        public DataType outputType() {
            return outputType;
        }

        @Override
        public ValueShape valueShape() {
            return valueShape;
        }

        @Override
        public Set<EntityScope> entityScopes() {
            return Jdk8Compat.setOf(EntityScope.USER);
        }

        @Override
        public String sourceFeatureName() {
            return "string-source";
        }
    }

    private static final class FixedBatchLayout implements BatchLayout {
        private final int rowCount;

        private FixedBatchLayout(int rowCount) {
            this.rowCount = rowCount;
        }

        @Override
        public int rowCount() {
            return rowCount;
        }

        @Override
        public BatchDomain domain() {
            return BatchDomain.OFFLINE_ROW;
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
}
