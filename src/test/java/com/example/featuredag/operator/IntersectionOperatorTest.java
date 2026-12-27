package com.example.featuredag.operator;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.operator.builtin.InitialBusinessOperators;
import com.example.featuredag.operator.builtin.IntersectionOperator;
import org.junit.Test;
import com.example.featuredag.api.*;
import com.example.featuredag.physical.ExecutionEnvironment;
import java.util.*;
import static org.junit.Assert.*;

public final class IntersectionOperatorTest {
    private final OperatorRegistry registry = OperatorRegistry.standard();

    @Test public void registersIndependentPureOperatorWithRecoverableNativeBatch() {
        assertEquals(32, InitialBusinessOperators.definitions().size());
        assertTrue(registry.require("intersection") instanceof IntersectionOperator);
        assertTrue(registry.require("intersection").deterministic());
        assertTrue(registry.require("intersection").sideEffectFree());
        assertTrue(registry.require("intersection").supportsSequenceView());
        assertEquals(BatchKernelKind.NATIVE, registry.batchKernelKind("intersection"));
        assertEquals(BatchKernelKind.NATIVE, registry.recoveringBatchKernelKind("intersection"));
        assertThrows(IllegalArgumentException.class,
                () -> registry.evaluate("intersection", Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(1))));
        assertThrows(IllegalArgumentException.class,
                () -> registry.evaluate("intersection", Jdk8Compat.<Object>listOf(
                        Jdk8Compat.listOf(1), Jdk8Compat.listOf(1), Jdk8Compat.listOf(1))));
    }

    @Test public void preservesLeftOrderDeduplicatesAndDoesNotModifyInputs() {
        List<String> left = Arrays.asList("b", "a", "b", "c");
        List<String> right = Arrays.asList("a", "b", "b", "d");
        Object result = intersection(left, right);
        assertEquals(Jdk8Compat.listOf("b", "a"), result);
        assertEquals(Arrays.asList("b", "a", "b", "c"), left);
        assertEquals(Arrays.asList("a", "b", "b", "d"), right);
        assertThrows(UnsupportedOperationException.class, () -> ((List<?>) result).clear());
        assertEquals(Jdk8Compat.listOf(), intersection(Jdk8Compat.listOf(), right));
        assertEquals(Jdk8Compat.listOf(), intersection(left, Jdk8Compat.listOf()));
        assertEquals(Jdk8Compat.listOf(), intersection(Jdk8Compat.listOf("x"), right));
        assertEquals(Arrays.asList(null, true), intersection(
                Arrays.asList(null, true, null, false), Arrays.asList(true, null)));
    }

    @Test public void comparesNumbersPreciselyAndRetainsLeftCarriers() {
        assertEquals(Jdk8Compat.listOf(2, 1), intersection(Jdk8Compat.listOf(2, 1, 2), Jdk8Compat.<Object>listOf(1L, 2.0)));
        assertEquals(Jdk8Compat.listOf(1L), intersection(Jdk8Compat.listOf(1L), Jdk8Compat.listOf(1.0)));
        assertEquals(Jdk8Compat.listOf(), intersection(Jdk8Compat.listOf(9007199254740993L), Jdk8Compat.listOf(9007199254740992.0)));
        assertEquals(Jdk8Compat.listOf(-0.0), intersection(Jdk8Compat.listOf(-0.0, 0.0), Jdk8Compat.listOf(0)));
    }

    @Test public void infersLeftTypeSequenceAndUnionOfScopes() {
        OperatorInference result = registry.infer("intersection", Jdk8Compat.<OperatorInputMetadata>listOf(
                new Input(DataType.INT, ValueShape.SEQUENCE, EntityScope.USER),
                new Input(DataType.DOUBLE, ValueShape.SEQUENCE, EntityScope.ITEM)));
        assertEquals(DataType.INT, result.outputType());
        assertEquals(ValueShape.SEQUENCE, result.valueShape());
        assertEquals(Jdk8Compat.setOf(EntityScope.USER, EntityScope.ITEM), result.entityScopes());
        for (DataType type : Jdk8Compat.listOf(DataType.INT, DataType.BIGINT, DataType.DOUBLE, DataType.STRING, DataType.BOOLEAN)) {
            Input input = new Input(type, ValueShape.SEQUENCE, EntityScope.USER);
            assertEquals(type, registry.infer("intersection", Jdk8Compat.<OperatorInputMetadata>listOf(input, input)).outputType());
        }
    }

    @Test public void rejectsInvalidInferenceAndRuntimeValuesEvenWithEmptyOtherSide() {
        Input strings = new Input(DataType.STRING, ValueShape.SEQUENCE, EntityScope.USER);
        for (Input bad : Jdk8Compat.listOf(new Input(DataType.INT, ValueShape.SCALAR, EntityScope.USER),
                new Input(DataType.EVENT_SEQUENCE, ValueShape.SEQUENCE, EntityScope.USER),
                new Input(DataType.OBJECT, ValueShape.SEQUENCE, EntityScope.USER),
                new Input(DataType.INT, ValueShape.SEQUENCE, EntityScope.USER))) {
            assertThrows(IllegalArgumentException.class,
                    () -> registry.infer("intersection", Jdk8Compat.<OperatorInputMetadata>listOf(strings, bad)));
        }
        for (Object bad : Arrays.<Object>asList(null, "scalar", Jdk8Compat.listOf(Jdk8Compat.mapOf("key", "a")),
                Jdk8Compat.listOf(Jdk8Compat.listOf(1)), Jdk8Compat.listOf(Double.NaN),
                Jdk8Compat.listOf(Double.POSITIVE_INFINITY), Jdk8Compat.<Object>listOf("a", 1))) {
            assertThrows(IllegalArgumentException.class, () -> intersection(bad, Jdk8Compat.listOf()));
            assertThrows(IllegalArgumentException.class, () -> intersection(Jdk8Compat.listOf(), bad));
        }
        assertThrows(IllegalArgumentException.class, () -> intersection(Jdk8Compat.listOf("1"), Jdk8Compat.listOf(1)));
    }

    @Test public void consumesViewsAndBatchMatchesEachSingleRow() {
        OperatorSequence view = new OperatorSequence() {
            public int size() { return 3; }
            public Object elementAt(int index) { return Arrays.asList("b", "a", "b").get(index); }
            public OperatorSequence filterByColumn(String column, Object value) { throw new UnsupportedOperationException(); }
        };
        assertEquals(Jdk8Compat.listOf("b", "a"), intersection(view, view));
        List<Object> left = Arrays.<Object>asList(view, Jdk8Compat.listOf(), Jdk8Compat.listOf("x", "a"));
        List<Object> right = Arrays.<Object>asList(Jdk8Compat.listOf("a", "b"), view, Jdk8Compat.listOf("a"));
        BatchLayout layout = new BatchLayout() {
            public BatchDomain domain() { return BatchDomain.OFFLINE_ROW; }
            public int rowCount() { return 3; }
            public int groupIndexAt(int index) { return -1; }
            public int indexInGroupAt(int index) { return index; }
        };
        BatchOperatorResult result = registry.evaluateBatch("intersection", new BatchOperatorCall(
                layout, Jdk8Compat.<BatchColumn>listOf(new ListBatchColumn(left), new ListBatchColumn(right))));
        for (int row = 0; row < 3; row++) assertEquals(intersection(left.get(row), right.get(row)), result.values().valueAt(row));
    }

    @Test
    public void executesIntersectionThroughPublicApi() {
        String configJson = "{"
                + "\"feature_set_name\":\"intersection-feature\","
                + "\"version\":\"1\","
                + "\"features\":["
                + "{\"name\":\"left_values\",\"raw_name\":\"left_values\","
                + "\"type\":\"STRING\",\"definition_type\":\"BASE\","
                + "\"entity_scopes\":[\"USER\"],\"value_shape\":\"SEQUENCE\"},"
                + "{\"name\":\"right_values\",\"raw_name\":\"right_values\","
                + "\"type\":\"STRING\",\"definition_type\":\"BASE\","
                + "\"entity_scopes\":[\"USER\"],\"value_shape\":\"SEQUENCE\"},"
                + "{\"name\":\"combined_values\",\"type\":\"STRING\","
                + "\"definition_type\":\"DERIVED\","
                + "\"expression\":\"intersection(left_values, right_values)\","
                + "\"output_policy\":\"OUTPUT\",\"entity_scopes\":[\"USER\"],"
                + "\"value_shape\":\"SEQUENCE\"}]}";
        FeatureDagEngine engine = FeatureDagEngine.init(
                configJson,
                InitOptions.builder().environment(ExecutionEnvironment.OFFLINE).build());
        Map<String, List<?>> inputs = new LinkedHashMap<String, List<?>>();
        inputs.put("left_values", Arrays.asList("a", "b"));
        inputs.put("right_values", Collections.singletonList("b"));

        GenerateResult result = engine.generate(
                new OfflineGenerateRequest("intersection-row", inputs));

        assertEquals(
                Collections.singletonList("b"),
                result.featureValues().get("combined_values"));
    }

    private Object intersection(Object left, Object right) {
        return registry.evaluate("intersection", Arrays.asList(left, right));
    }

    private static final class Input implements OperatorInputMetadata {
        private final DataType outputType;
        private final ValueShape valueShape;
        private final EntityScope scope;

        private Input(DataType outputType, ValueShape valueShape, EntityScope scope) {
            this.outputType = outputType;
            this.valueShape = valueShape;
            this.scope = scope;
        }

        @Override public DataType outputType() { return outputType; }
        @Override public ValueShape valueShape() { return valueShape; }
        @Override public Set<EntityScope> entityScopes() { return Jdk8Compat.setOf(scope); }
        @Override public String sourceFeatureName() { return null; }
    }
}
