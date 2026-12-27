package com.example.featuredag.operator;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public final class FirstElementOperatorTest {
    private final OperatorRegistry registry = OperatorRegistry.standard();

    @Test
    public void registersPureUnaryOperatorWithScalarBatchAdapter() {
        OperatorDefinition operator = registry.require("first_element");
        assertTrue(operator.deterministic());
        assertTrue(operator.sideEffectFree());
        assertTrue(operator.supportsSequenceView());
        assertEquals(BatchKernelKind.SCALAR_ADAPTER, registry.batchKernelKind("first_element"));
        assertThrows(IllegalArgumentException.class,
                () -> registry.evaluate("first_element", Jdk8Compat.<Object>listOf()));
        assertThrows(IllegalArgumentException.class,
                () -> registry.evaluate("first_element", Jdk8Compat.<Object>listOf(
                        Jdk8Compat.listOf(1), Jdk8Compat.listOf(2))));
    }

    @Test
    public void returnsFirstElementWithoutChangingItsCarrierOrInput() {
        for (Object first : Jdk8Compat.<Object>listOf("A", 7, 1791281209L, 1.5, true)) {
            List<Object> sequence = Arrays.<Object>asList(first, "unused");
            assertSame(first, evaluate(sequence));
            assertEquals(Arrays.<Object>asList(first, "unused"), sequence);
        }
        assertNull(evaluate(Arrays.<Object>asList(null, "B")));
    }

    @Test
    public void infersScalarWithOriginalElementTypeAndScope() {
        for (DataType type : Jdk8Compat.listOf(DataType.STRING, DataType.INT, DataType.BIGINT,
                DataType.DOUBLE, DataType.BOOLEAN)) {
            OperatorInference result = registry.infer("first_element",
                    Jdk8Compat.listOf(new Input(type, ValueShape.SEQUENCE)));
            assertEquals(type, result.outputType());
            assertEquals(ValueShape.SCALAR, result.valueShape());
            assertEquals(Jdk8Compat.setOf(EntityScope.USER), result.entityScopes());
        }
        for (Input invalid : Jdk8Compat.listOf(new Input(DataType.STRING, ValueShape.SCALAR),
                new Input(DataType.INT, ValueShape.CANDIDATE_VECTOR),
                new Input(DataType.EVENT_SEQUENCE, ValueShape.SEQUENCE))) {
            assertThrows(IllegalArgumentException.class,
                    () -> registry.infer("first_element", Jdk8Compat.listOf(invalid)));
        }
    }

    @Test
    public void rejectsEmptyNullAndNonSequenceValues() {
        for (Object invalid : Arrays.<Object>asList(Jdk8Compat.listOf(), null, "A", 3,
                Jdk8Compat.listOf(Jdk8Compat.<String, Object>mapOf("key", "value")),
                Jdk8Compat.listOf(Jdk8Compat.listOf(1)))) {
            assertThrows(IllegalArgumentException.class, () -> evaluate(invalid));
        }
        assertEquals(DataType.UNKNOWN, registry.infer("first_element",
                Jdk8Compat.listOf(new Input(DataType.OBJECT, ValueShape.SEQUENCE))).outputType());
    }

    @Test
    public void readsOnlyFirstLogicalViewElementAndPreservesBatchOrder() {
        OperatorSequence view = new OperatorSequence() {
            public int size() { return 100; }
            public Object elementAt(int index) {
                assertEquals(0, index);
                return "selected-first";
            }
            public OperatorSequence filterByColumn(String column, Object value) {
                throw new UnsupportedOperationException();
            }
        };
        assertEquals("selected-first", evaluate(view));
        BatchLayout layout = new BatchLayout() {
            public BatchDomain domain() { return BatchDomain.OFFLINE_ROW; }
            public int rowCount() { return 3; }
            public int groupIndexAt(int row) { return -1; }
            public int indexInGroupAt(int row) { return row; }
        };
        BatchOperatorResult result = registry.evaluateBatch("first_element", new BatchOperatorCall(
                layout, Jdk8Compat.<BatchColumn>listOf(new ListBatchColumn(
                        Jdk8Compat.<Object>listOf(
                                view, Jdk8Compat.listOf("B", "C"), Jdk8Compat.listOf("D"))))));
        assertEquals(3, result.values().size());
        assertEquals("selected-first", result.values().valueAt(0));
        assertEquals("B", result.values().valueAt(1));
        assertEquals("D", result.values().valueAt(2));
        BatchOperatorEvaluationException failure = assertThrows(BatchOperatorEvaluationException.class,
                () -> registry.evaluateBatch("first_element", new BatchOperatorCall(layout,
                        Jdk8Compat.<BatchColumn>listOf(new ListBatchColumn(
                                Jdk8Compat.<Object>listOf(
                                        Jdk8Compat.listOf("A"),
                                        Jdk8Compat.listOf(),
                                        Jdk8Compat.listOf("C")))))));
        assertEquals(1, failure.rowIndex());
    }

    @Test
    public void executesLiteralNamedSequenceAndNestedSelectionThroughPublicApi() {
        String config = "{\"feature_set_name\":\"first-element\",\"version\":\"1\",\"features\":[\n"
                + "  {\"name\":\"auid_hwdsp_clk_ts_seq_time_365d\",\"type\":\"BIGINT\",\"definition_type\":\"BASE\",\n"
                + "   \"entity_scopes\":[\"USER\"],\"value_shape\":\"SEQUENCE\"},\n"
                + "  {\"name\":\"first_ts\",\"type\":\"BIGINT\",\"definition_type\":\"DERIVED\",\n"
                + "   \"expression\":\"first_element(auid_hwdsp_clk_ts_seq_time_365d)\",\"dft\":-1},\n"
                + "  {\"name\":\"first_string\",\"type\":\"STRING\",\"definition_type\":\"DERIVED\",\n"
                + "   \"expression\":\"first_element(['A', 'B'])\"},\n"
                + "  {\"name\":\"selected_ts\",\"type\":\"BIGINT\",\"definition_type\":\"DERIVED\",\n"
                + "   \"expression\":\"first_element(slice_by_indices(auid_hwdsp_clk_ts_seq_time_365d, [1, 0]))\",\"dft\":-1}\n"
                + "]}\n";
        FeatureDagEngine engine = FeatureDagEngine.init(config,
                InitOptions.builder().environment(ExecutionEnvironment.OFFLINE).build());
        Map<String, List<?>> values = engine.generate(new OfflineGenerateRequest("row",
                Jdk8Compat.<String, List<?>>mapOf(
                        "auid_hwdsp_clk_ts_seq_time_365d",
                        Jdk8Compat.listOf(1791281209L, 1791281000L)))).featureValues();
        assertEquals(Jdk8Compat.listOf("A"), values.get("first_string"));
        assertEquals(Jdk8Compat.listOf(1791281209L), values.get("first_ts"));
        assertEquals(Jdk8Compat.listOf(1791281000L), values.get("selected_ts"));
        assertEquals(Jdk8Compat.listOf(-1L), engine.generate(new OfflineGenerateRequest("empty",
                Jdk8Compat.<String, List<?>>mapOf(
                        "auid_hwdsp_clk_ts_seq_time_365d", Jdk8Compat.<Object>listOf())))
                .featureValues().get("first_ts"));
    }

    private Object evaluate(Object sequence) {
        return registry.evaluate("first_element", Collections.singletonList(sequence));
    }

    private static final class Input implements OperatorInputMetadata {
        private final DataType outputType;
        private final ValueShape valueShape;

        private Input(DataType outputType, ValueShape valueShape) {
            this.outputType = outputType;
            this.valueShape = valueShape;
        }

        @Override public DataType outputType() { return outputType; }
        @Override public ValueShape valueShape() { return valueShape; }
        @Override public Set<EntityScope> entityScopes() { return Jdk8Compat.setOf(EntityScope.USER); }
        @Override public String sourceFeatureName() { return null; }
    }
}
