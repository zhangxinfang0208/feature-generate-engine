package com.example.featuredag.operator;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.definition.FeatureRole;
import com.example.featuredag.definition.OutputPolicy;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.PhysicalPlan;
import com.example.featuredag.physical.PhysicalPlanner;
import com.example.featuredag.planning.LogicalDagOptimizer;
import com.example.featuredag.runtime.DagRuntime;
import com.example.featuredag.runtime.ExecutionContext;
import com.example.featuredag.runtime.ExecutionResult;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 数值极值与四则运算算子的序列逐元素、标量广播及等长约束测试。 */
public final class NumericSequenceOperatorsTest {
    @Test
    public void inferenceReturnsSequenceWhenAnyNumericOperandIsSequence() {
        OperatorRegistry registry = OperatorRegistry.standard();
        TestInput intSequence = new TestInput(
                DataType.INT, Jdk8Compat.setOf(EntityScope.USER), ValueShape.SEQUENCE);
        TestInput doubleScalar = new TestInput(
                DataType.DOUBLE, Jdk8Compat.setOf(EntityScope.ITEM), ValueShape.SCALAR);

        for (String name : new String[] {"min", "max", "add", "sub", "mul", "div"}) {
            OperatorInference sequenceLeft = registry.infer(
                    name, Jdk8Compat.<OperatorInputMetadata>listOf(intSequence, doubleScalar));
            assertEquals(name, DataType.DOUBLE, sequenceLeft.outputType());
            assertEquals(name, ValueShape.SEQUENCE, sequenceLeft.valueShape());
            assertEquals(
                    name,
                    Jdk8Compat.setOf(EntityScope.USER, EntityScope.ITEM),
                    sequenceLeft.entityScopes());

            OperatorInference sequenceRight = registry.infer(
                    name, Jdk8Compat.<OperatorInputMetadata>listOf(doubleScalar, intSequence));
            assertEquals(name, ValueShape.SEQUENCE, sequenceRight.valueShape());
            assertTrue(name + " sequence view", registry.require(name).supportsSequenceView());
        }

        assertEquals(
                ValueShape.SCALAR,
                registry.infer("add", Jdk8Compat.<OperatorInputMetadata>listOf(doubleScalar, doubleScalar)).valueShape());
    }

    @Test
    public void inferenceRejectsNonNumericSequenceElements() {
        OperatorRegistry registry = OperatorRegistry.standard();
        TestInput stringSequence = new TestInput(
                DataType.STRING, Jdk8Compat.setOf(EntityScope.USER), ValueShape.SEQUENCE);
        TestInput intScalar = new TestInput(
                DataType.INT, Jdk8Compat.setOf(EntityScope.USER), ValueShape.SCALAR);

        IllegalArgumentException rejected = assertThrows(
                IllegalArgumentException.class,
                () -> registry.infer("add", Jdk8Compat.<OperatorInputMetadata>listOf(stringSequence, intScalar)));
        assertTrue(rejected.getMessage(), rejected.getMessage().contains("numeric input"));
    }

    @Test
    public void inferenceRejectsUnsupportedNumericValueShape() {
        OperatorRegistry registry = OperatorRegistry.standard();
        TestInput numericObject = new TestInput(
                DataType.INT, Jdk8Compat.setOf(EntityScope.USER), ValueShape.OBJECT);
        TestInput intScalar = new TestInput(
                DataType.INT, Jdk8Compat.setOf(EntityScope.USER), ValueShape.SCALAR);

        IllegalArgumentException rejected = assertThrows(
                IllegalArgumentException.class,
                () -> registry.infer("max", Jdk8Compat.<OperatorInputMetadata>listOf(numericObject, intScalar)));
        assertTrue(rejected.getMessage(), rejected.getMessage().contains("value shape"));
    }

    @Test
    public void singleKernelBroadcastsScalarsAndZipsEqualLengthSequences() {
        OperatorRegistry registry = OperatorRegistry.standard();

        assertEquals(
                Jdk8Compat.listOf(11L, 12L),
                registry.evaluate("add", Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(1, 2), 10)));
        assertEquals(
                Jdk8Compat.listOf(9L, 7L),
                registry.evaluate("sub", Jdk8Compat.<Object>listOf(10, Jdk8Compat.listOf(1, 3))));
        assertEquals(
                Jdk8Compat.listOf(8L, 15L),
                registry.evaluate(
                        "mul",
                        Jdk8Compat.<Object>listOf(
                                new TestOperatorSequence(Jdk8Compat.listOf(2, 3)),
                                Jdk8Compat.listOf(4, 5))));
        assertEquals(
                Jdk8Compat.listOf(2.5, 0.0),
                registry.evaluate("div", Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(10, 8), Jdk8Compat.listOf(4, 0))));
        assertEquals(
                Jdk8Compat.listOf(2, 1),
                registry.evaluate("min", Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(3, 1), 2)));
        assertEquals(
                Jdk8Compat.listOf(3, 4),
                registry.evaluate("max", Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(3, 1), Jdk8Compat.listOf(2, 4))));
        assertEquals(
                Jdk8Compat.listOf(0, 1),
                registry.evaluate("min", Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(3, 1), 2, Jdk8Compat.listOf(0, 5))));
        assertEquals(
                Jdk8Compat.listOf(),
                registry.evaluate("add", Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(), 2)));
    }

    @Test
    public void sequenceEvaluationRejectsLengthMismatchAndReportsElementIndex() {
        OperatorRegistry registry = OperatorRegistry.standard();

        IllegalArgumentException mismatch = assertThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate(
                        "add", Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(1, 2), Jdk8Compat.listOf(3))));
        assertTrue(mismatch.getMessage(), mismatch.getMessage().contains("equal length"));

        IllegalArgumentException variadicMismatch = assertThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate(
                        "max", Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(1, 2), 3, Jdk8Compat.listOf(4))));
        assertTrue(
                variadicMismatch.getMessage(),
                variadicMismatch.getMessage().contains("equal length"));

        IllegalArgumentException badElement = assertThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate(
                        "div", Jdk8Compat.<Object>listOf(Arrays.<Object>asList(4, "x"), 2)));
        assertTrue(badElement.getMessage(), badElement.getMessage().contains("sequence index 1"));
    }

    @Test
    public void sequenceElementAccessFailureReportsLogicalIndex() {
        OperatorRegistry registry = OperatorRegistry.standard();

        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate(
                        "add", Jdk8Compat.<Object>listOf(new ThrowingOperatorSequence(), 1)));
        assertTrue(failure.getMessage(), failure.getMessage().contains("sequence index 1"));
        assertTrue(failure.getMessage(), failure.getMessage().contains("cannot read element"));
    }

    @Test
    public void scalarBatchAdapterEvaluatesOneSequencePerBatchRow() {
        OperatorRegistry registry = OperatorRegistry.standard();
        BatchOperatorCall call = new BatchOperatorCall(
                new FixedBatchLayout(BatchDomain.OFFLINE_ROW, 2),
                Jdk8Compat.<BatchColumn>listOf(
                        new ListBatchColumn(Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(1, 2), Jdk8Compat.listOf(3, 4))),
                        new ListBatchColumn(Jdk8Compat.listOf(10, 20))));

        BatchOperatorResult result = registry.evaluateBatch(
                "add", call, BatchKernelKind.SCALAR_ADAPTER);
        assertEquals(Jdk8Compat.listOf(11L, 12L), result.values().valueAt(0));
        assertEquals(Jdk8Compat.listOf(23L, 24L), result.values().valueAt(1));

        BatchOperatorCall mismatch = new BatchOperatorCall(
                new FixedBatchLayout(BatchDomain.OFFLINE_ROW, 2),
                Jdk8Compat.<BatchColumn>listOf(
                        new ListBatchColumn(Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(1), Jdk8Compat.listOf(2, 3))),
                        new ListBatchColumn(Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(4), Jdk8Compat.listOf(5)))));
        BatchOperatorEvaluationException failure = assertThrows(
                BatchOperatorEvaluationException.class,
                () -> registry.evaluateBatch(
                        "mul", mismatch, BatchKernelKind.SCALAR_ADAPTER));
        assertEquals(1, failure.rowIndex());
        assertTrue(failure.getCause().getMessage().contains("equal length"));
    }

    @Test
    public void allSixOperatorsExecuteInOneSequenceDag() {
        FeatureDefinition numbers = FeatureDefinition.builder()
                .name("numbers")
                .role(FeatureRole.RAW)
                .dataType(DataType.DOUBLE)
                .addEntityScope(EntityScope.USER)
                .sourceBinding("numbers")
                .declaredValueShape(ValueShape.SEQUENCE)
                .build();
        FeatureDefinition offset = FeatureDefinition.raw(
                "offset", DataType.DOUBLE, EntityScope.USER, 1.0);
        FeatureDefinition resultFeature = FeatureDefinition.builder()
                .name("result")
                .role(FeatureRole.DERIVED)
                .dataType(DataType.DOUBLE)
                .expressionContent(
                        "min(max(div(mul(sub(add(numbers, offset), 1), 2), 2), 1), 5)")
                .outputPolicy(OutputPolicy.OUTPUT)
                .declaredValueShape(ValueShape.SEQUENCE)
                .build();

        OperatorRegistry registry = OperatorRegistry.standard();
        LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), registry)
                .build(Jdk8Compat.listOf(numbers, offset, resultFeature), Jdk8Compat.setOf("result"));
        assertEquals(ValueShape.SEQUENCE, dag.featureOutput("result").valueShape());
        PhysicalPlan plan = new PhysicalPlanner(registry).plan(
                new LogicalDagOptimizer(registry).analyze(dag),
                ExecutionEnvironment.OFFLINE,
                "numeric-sequence-operators");
        ExecutionResult result = new DagRuntime(registry).execute(
                plan,
                ExecutionContext.offlineRow(
                        "numeric-sequence-operators",
                        Jdk8Compat.<String, Object>mapOf("numbers", Jdk8Compat.listOf(0.0, 2.0, 6.0), "offset", 2.0)));

        assertEquals(Jdk8Compat.listOf(1.0, 3.0, 5.0), result.feature("result").raw());
    }

    private static final class TestInput implements OperatorInputMetadata {
        private final DataType outputType;
        private final Set<EntityScope> entityScopes;
        private final ValueShape valueShape;

        private TestInput(
                DataType outputType,
                Set<EntityScope> entityScopes,
                ValueShape valueShape) {
            this.outputType = outputType;
            this.entityScopes = entityScopes;
            this.valueShape = valueShape;
        }

        @Override
        public DataType outputType() {
            return outputType;
        }

        @Override
        public Set<EntityScope> entityScopes() {
            return entityScopes;
        }

        @Override
        public ValueShape valueShape() {
            return valueShape;
        }

        @Override
        public String sourceFeatureName() {
            return "test-source";
        }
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

    private static final class TestOperatorSequence implements OperatorSequence {
        private final List<?> values;

        private TestOperatorSequence(List<?> values) {
            this.values = Jdk8Compat.<Object>copyOfList(values);
        }

        @Override
        public int size() {
            return values.size();
        }

        @Override
        public Object elementAt(int index) {
            return values.get(index);
        }

        @Override
        public OperatorSequence filterByColumn(String column, Object value) {
            return this;
        }
    }

    private static final class ThrowingOperatorSequence implements OperatorSequence {
        @Override
        public int size() {
            return 2;
        }

        @Override
        public Object elementAt(int index) {
            if (index == 1) throw new IllegalStateException("cannot read element");
            return Integer.valueOf(2);
        }

        @Override
        public OperatorSequence filterByColumn(String column, Object value) {
            return this;
        }
    }
}
