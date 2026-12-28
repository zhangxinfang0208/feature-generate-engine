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

import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** discrete 与 log_base 的数值序列契约测试。 */
public final class DiscreteAndLogBaseSequenceOperatorsTest {
    @Test
    public void discreteBucketsEachValueAgainstSharedBoundaries() {
        OperatorRegistry registry = OperatorRegistry.standard();

        assertEquals(
                Jdk8Compat.listOf(0, 1, 2),
                registry.evaluate(
                        "discrete",
                        Jdk8Compat.<Object>listOf(
                                Jdk8Compat.listOf(5, 15, 25), Jdk8Compat.listOf(10, 20))));
        assertEquals(
                Jdk8Compat.listOf(),
                registry.evaluate(
                        "discrete",
                        Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(), Jdk8Compat.listOf(10, 20))));
    }

    @Test
    public void discreteInferenceFollowsOnlyTheValueShape() {
        OperatorRegistry registry = OperatorRegistry.standard();
        TestInput sequenceValue = new TestInput(DataType.INT, ValueShape.SEQUENCE);
        TestInput scalarValue = new TestInput(DataType.INT, ValueShape.SCALAR);
        TestInput boundaries = new TestInput(DataType.INT, ValueShape.SEQUENCE);

        OperatorInference sequence = registry.infer(
                "discrete", Jdk8Compat.listOf(sequenceValue, boundaries));
        assertEquals(DataType.INT, sequence.outputType());
        assertEquals(ValueShape.SEQUENCE, sequence.valueShape());
        assertEquals(
                ValueShape.SCALAR,
                registry.infer("discrete", Jdk8Compat.listOf(scalarValue, boundaries)).valueShape());
        assertTrue(registry.require("discrete").supportsSequenceView());
    }

    @Test
    public void logBaseBroadcastsValueAndBaseSequences() {
        OperatorRegistry registry = OperatorRegistry.standard();

        assertEquals(
                Jdk8Compat.listOf(0.0, 3.0, 6.0),
                registry.evaluate(
                        "log_base", Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(1, 8, 128), 2, 64)));
        assertEquals(
                Jdk8Compat.listOf(6.0, 3.0, 2.0),
                registry.evaluate(
                        "log_base", Jdk8Compat.<Object>listOf(64, Jdk8Compat.listOf(2, 4, 8), 64)));
        assertEquals(
                Jdk8Compat.listOf(3.0, 2.0),
                registry.evaluate(
                        "log_base",
                        Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(8, 16), Jdk8Compat.listOf(2, 4), 64)));
        assertEquals(
                Jdk8Compat.listOf(),
                registry.evaluate("log_base", Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(), 2, 64)));
    }

    @Test
    public void logBaseRejectsMismatchedValueAndBaseSequences() {
        OperatorRegistry registry = OperatorRegistry.standard();

        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate(
                        "log_base",
                        Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(8, 16), Jdk8Compat.listOf(2), 64)));

        assertTrue(failure.getMessage(), failure.getMessage().contains("equal length"));
    }

    @Test
    public void logBaseInferenceFollowsValueAndBaseButNotUpboundShape() {
        OperatorRegistry registry = OperatorRegistry.standard();
        TestInput scalar = new TestInput(DataType.INT, ValueShape.SCALAR);
        TestInput sequence = new TestInput(DataType.DOUBLE, ValueShape.SEQUENCE);

        assertEquals(
                ValueShape.SEQUENCE,
                registry.infer("log_base", Jdk8Compat.listOf(sequence, scalar, scalar)).valueShape());
        assertEquals(
                ValueShape.SEQUENCE,
                registry.infer("log_base", Jdk8Compat.listOf(scalar, sequence, scalar)).valueShape());
        assertEquals(
                ValueShape.SCALAR,
                registry.infer("log_base", Jdk8Compat.listOf(scalar, scalar, scalar)).valueShape());
        assertTrue(registry.require("log_base").supportsSequenceView());

        OperatorInference scoped = registry.infer(
                "log_base",
                Jdk8Compat.listOf(
                        new TestInput(
                                DataType.DOUBLE,
                                ValueShape.SEQUENCE,
                                Jdk8Compat.setOf(EntityScope.USER)),
                        new TestInput(
                                DataType.INT,
                                ValueShape.SCALAR,
                                Jdk8Compat.setOf(EntityScope.ITEM)),
                        new TestInput(
                                DataType.INT,
                                ValueShape.SCALAR,
                                Jdk8Compat.setOf(EntityScope.SCENE))));
        assertEquals(
                Jdk8Compat.setOf(EntityScope.USER, EntityScope.ITEM, EntityScope.SCENE),
                scoped.entityScopes());

        IllegalArgumentException rejectedUpbound = assertThrows(
                IllegalArgumentException.class,
                () -> registry.infer("log_base", Jdk8Compat.listOf(scalar, scalar, sequence)));
        assertTrue(
                rejectedUpbound.getMessage(),
                rejectedUpbound.getMessage().contains("upbound")
                        && rejectedUpbound.getMessage().contains("scalar"));
    }

    @Test
    public void discreteAndLogBaseConsumeSequenceViews() {
        OperatorRegistry registry = OperatorRegistry.standard();

        assertEquals(
                Jdk8Compat.listOf(0, 1),
                registry.evaluate(
                        "discrete",
                        Jdk8Compat.<Object>listOf(
                                new TestOperatorSequence(Jdk8Compat.listOf(5, 15)),
                                new TestOperatorSequence(Jdk8Compat.listOf(10)))));
        assertEquals(
                Jdk8Compat.listOf(3.0, 2.0),
                registry.evaluate(
                        "log_base",
                        Jdk8Compat.<Object>listOf(
                                new TestOperatorSequence(Jdk8Compat.listOf(8, 16)),
                                new TestOperatorSequence(Jdk8Compat.listOf(2, 4)),
                                64)));
    }

    @Test
    public void discreteInferenceRejectsNonNumericValuesAndScalarBoundaries() {
        OperatorRegistry registry = OperatorRegistry.standard();
        TestInput stringSequence = new TestInput(DataType.STRING, ValueShape.SEQUENCE);
        TestInput numericSequence = new TestInput(DataType.INT, ValueShape.SEQUENCE);
        TestInput numericScalar = new TestInput(DataType.INT, ValueShape.SCALAR);

        IllegalArgumentException nonNumericValue = assertThrows(
                IllegalArgumentException.class,
                () -> registry.infer(
                        "discrete", Jdk8Compat.listOf(stringSequence, numericSequence)));
        assertTrue(
                nonNumericValue.getMessage(),
                nonNumericValue.getMessage().contains("numeric value"));

        IllegalArgumentException scalarBoundaries = assertThrows(
                IllegalArgumentException.class,
                () -> registry.infer(
                        "discrete", Jdk8Compat.listOf(numericScalar, numericScalar)));
        assertTrue(
                scalarBoundaries.getMessage(),
                scalarBoundaries.getMessage().contains("boundaries")
                        && scalarBoundaries.getMessage().contains("sequence"));

        IllegalArgumentException nonNumericBoundaries = assertThrows(
                IllegalArgumentException.class,
                () -> registry.infer(
                        "discrete", Jdk8Compat.listOf(numericScalar, stringSequence)));
        assertTrue(
                nonNumericBoundaries.getMessage(),
                nonNumericBoundaries.getMessage().contains("numeric boundaries"));
    }

    @Test
    public void logBaseValidatesSharedUpboundEvenForEmptyValueSequence() {
        OperatorRegistry registry = OperatorRegistry.standard();

        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate("log_base", Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(), 2, 0)));

        assertTrue(failure.getMessage(), failure.getMessage().contains("upbound"));
    }

    @Test
    public void arrayLiteralSequencesBuildAndExecuteThroughDag() {
        FeatureDefinition bucketed = FeatureDefinition.builder()
                .name("bucketed")
                .role(FeatureRole.DERIVED)
                .dataType(DataType.INT)
                .expressionContent("discrete([5, 15, 25], [10, 20])")
                .outputPolicy(OutputPolicy.OUTPUT)
                .declaredValueShape(ValueShape.SEQUENCE)
                .build();
        FeatureDefinition logged = FeatureDefinition.builder()
                .name("logged")
                .role(FeatureRole.DERIVED)
                .dataType(DataType.DOUBLE)
                .expressionContent("log_base([1, 8, 128], 2, 64)")
                .outputPolicy(OutputPolicy.OUTPUT)
                .declaredValueShape(ValueShape.SEQUENCE)
                .build();
        OperatorRegistry registry = OperatorRegistry.standard();
        LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), registry)
                .build(Jdk8Compat.listOf(bucketed, logged), Jdk8Compat.setOf("bucketed", "logged"));
        PhysicalPlan plan = new PhysicalPlanner(registry).plan(
                new LogicalDagOptimizer(registry).analyze(dag),
                ExecutionEnvironment.OFFLINE,
                "discrete-log-base-sequences");
        ExecutionResult result = new DagRuntime(registry).execute(
                plan,
                ExecutionContext.offlineRow(
                        "discrete-log-base-sequences", Jdk8Compat.<String, Object>mapOf()));

        assertEquals(Jdk8Compat.listOf(0, 1, 2), result.feature("bucketed").raw());
        assertEquals(Jdk8Compat.listOf(0.0, 3.0, 6.0), result.feature("logged").raw());
    }

    @Test
    public void scalarBatchAdapterKeepsSequenceDimensionsInsideEachRow() {
        OperatorRegistry registry = OperatorRegistry.standard();
        assertEquals(BatchKernelKind.SCALAR_ADAPTER, registry.batchKernelKind("discrete"));
        assertEquals(BatchKernelKind.SCALAR_ADAPTER, registry.batchKernelKind("log_base"));

        BatchOperatorCall discreteCall = new BatchOperatorCall(
                new FixedBatchLayout(BatchDomain.OFFLINE_ROW, 2),
                Jdk8Compat.<BatchColumn>listOf(
                        new ListBatchColumn(Jdk8Compat.<Object>listOf(
                                Jdk8Compat.listOf(5, 15), Jdk8Compat.listOf(25))),
                        new ListBatchColumn(Jdk8Compat.<Object>listOf(
                                Jdk8Compat.listOf(10), Jdk8Compat.listOf(10, 20)))));
        BatchOperatorResult discreteResult = registry.evaluateBatch(
                "discrete", discreteCall, BatchKernelKind.SCALAR_ADAPTER);
        assertEquals(Jdk8Compat.listOf(0, 1), discreteResult.values().valueAt(0));
        assertEquals(Jdk8Compat.listOf(2), discreteResult.values().valueAt(1));

        BatchOperatorCall logCall = new BatchOperatorCall(
                new FixedBatchLayout(BatchDomain.OFFLINE_ROW, 2),
                Jdk8Compat.<BatchColumn>listOf(
                        new ListBatchColumn(Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(1, 8), 64)),
                        new ListBatchColumn(Jdk8Compat.<Object>listOf(2, Jdk8Compat.listOf(2, 4))),
                        new ListBatchColumn(Jdk8Compat.<Object>listOf(64, 64))));
        BatchOperatorResult logResult = registry.evaluateBatch(
                "log_base", logCall, BatchKernelKind.SCALAR_ADAPTER);
        assertEquals(Jdk8Compat.listOf(0.0, 3.0), logResult.values().valueAt(0));
        assertEquals(Jdk8Compat.listOf(6.0, 3.0), logResult.values().valueAt(1));
    }

    private static final class TestInput implements OperatorInputMetadata {
        private final DataType outputType;
        private final ValueShape valueShape;
        private final Set<EntityScope> entityScopes;

        private TestInput(
                DataType outputType,
                ValueShape valueShape,
                Set<EntityScope> entityScopes) {
            this.outputType = outputType;
            this.valueShape = valueShape;
            this.entityScopes = entityScopes;
        }

        private TestInput(DataType outputType, ValueShape valueShape) {
            this(outputType, valueShape, Jdk8Compat.setOf(EntityScope.USER));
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
            return entityScopes;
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
            this.values = Jdk8Compat.copyOfList(values);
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
}
