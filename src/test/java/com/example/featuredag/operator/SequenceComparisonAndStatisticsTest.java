package com.example.featuredag.operator;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.operator.builtin.*;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public final class SequenceComparisonAndStatisticsTest {
    private final OperatorRegistry registry = OperatorRegistry.standard();
    private static final List<Integer> TIMES = Jdk8Compat.listOf(1, 3, 5, 7, 9, 12, 19);
    private static final List<String> NAMES = Jdk8Compat.listOf(
            "compare_smaller", "compare_greater", "concat_seq", "calc_seq_sub", "mean");

    @Test
    public void registersFiveIndependentPureOperatorsWithScalarBatchAdapters() {
        assertEquals(32, InitialBusinessOperators.definitions().size());
        List<Class<?>> classes = Jdk8Compat.<Class<?>>listOf(CompareSmallerOperator.class, CompareGreaterOperator.class,
                ConcatSequenceOperator.class, CalculateSequenceSubOperator.class, MeanOperator.class);
        for (int i = 0; i < NAMES.size(); i++) {
            String name = NAMES.get(i);
            OperatorDefinition operator = registry.require(name);
            assertEquals(classes.get(i), operator.getClass());
            assertTrue(operator.deterministic());
            assertTrue(operator.sideEffectFree());
            assertTrue(operator.supportsSequenceView());
            int arity = i < 3 ? 2 : 1;
            assertEquals(arity, operator.minArguments());
            assertEquals(arity, operator.maxArguments());
            assertEquals(BatchKernelKind.SCALAR_ADAPTER, registry.batchKernelKind(name));
            assertThrows(IllegalArgumentException.class, () -> registry.evaluate(name, Jdk8Compat.<Object>listOf()));
            assertThrows(IllegalArgumentException.class,
                    () -> registry.evaluate(name, Collections.<Object>nCopies(arity + 1, TIMES)));
        }
    }

    @Test
    public void reproducesRequestedExamplesAndPreservesInputs() {
        assertEquals(Jdk8Compat.listOf(0, 1, 2, 3), evaluate("compare_smaller", TIMES, 8));
        assertEquals(Jdk8Compat.listOf(4, 5, 6), evaluate("compare_greater", TIMES, 8));
        List<String> left = new ArrayList<String>(Jdk8Compat.listOf("a", "b", "c"));
        List<String> right = new ArrayList<String>(Jdk8Compat.listOf("d", "e", "f", "a"));
        Object concatenated = evaluate("concat_seq", left, right);
        assertEquals(Jdk8Compat.listOf("a", "b", "c", "d", "e", "f", "a"), concatenated);
        assertEquals(Jdk8Compat.listOf("a", "b", "c"), left);
        assertEquals(Jdk8Compat.listOf("d", "e", "f", "a"), right);
        left.clear();
        right.clear();
        assertEquals(7, ((List<?>) concatenated).size());
        Object differences = evaluate("calc_seq_sub", TIMES);
        assertEquals(Jdk8Compat.listOf(2L, 2L, 2L, 2L, 3L, 7L), differences);
        assertEquals(3.0, evaluate("mean", differences));
        assertEquals(Jdk8Compat.listOf(1, 3, 5, 7, 9, 12, 19), TIMES);
        for (Object output : Jdk8Compat.<Object>listOf(concatenated, differences, evaluate("compare_smaller", TIMES, 8),
                evaluate("compare_greater", TIMES, 8))) {
            assertThrows(UnsupportedOperationException.class, () -> ((List<?>) output).clear());
        }
    }

    @Test
    public void comparesUnsortedRepeatedValuesStrictlyWithoutLosingBigintPrecision() {
        List<Number> values = Jdk8Compat.<Number>listOf(9, 8L, -1, 8.0, 12, 3.5);
        assertEquals(Jdk8Compat.listOf(2, 5), evaluate("compare_smaller", values, 8));
        assertEquals(Jdk8Compat.listOf(0, 4), evaluate("compare_greater", values, 8));
        long boundary = 9007199254740992L;
        List<Long> big = Jdk8Compat.listOf(boundary + 1, boundary, boundary - 1);
        assertEquals(Jdk8Compat.listOf(0), evaluate("compare_greater", big, (double) boundary));
        assertEquals(Jdk8Compat.listOf(2), evaluate("compare_smaller", big, (double) boundary));
        assertEquals(Jdk8Compat.listOf(), evaluate("compare_greater", Jdk8Compat.listOf(8, 8), 8));
        assertEquals(Jdk8Compat.listOf(), evaluate("compare_smaller", Jdk8Compat.listOf(), 8));
        assertEquals(Jdk8Compat.listOf(), evaluate("compare_greater", Jdk8Compat.listOf(), 8));
    }

    @Test
    public void computesSignedDifferencesAndFractionalMeansWithoutIntermediateOverflow() {
        assertEquals(Jdk8Compat.listOf(-2L, 0L, 4L), evaluate("calc_seq_sub", Jdk8Compat.listOf(5, 3, 3, 7)));
        assertEquals(Jdk8Compat.listOf(0.2, -0.4), evaluate("calc_seq_sub", Jdk8Compat.listOf(0.1, 0.3, -0.1)));
        assertEquals(Jdk8Compat.listOf(1L), evaluate("calc_seq_sub", Jdk8Compat.listOf(Long.MAX_VALUE - 1, Long.MAX_VALUE)));
        assertEquals(Jdk8Compat.listOf(), evaluate("calc_seq_sub", Jdk8Compat.listOf()));
        assertEquals(Jdk8Compat.listOf(), evaluate("calc_seq_sub", Jdk8Compat.listOf(2)));
        assertEquals(1.5, evaluate("mean", Jdk8Compat.listOf(1, 2)));
        assertEquals(-2.5, evaluate("mean", Jdk8Compat.listOf(-2, -3)));
        assertEquals(0.2, evaluate("mean", Jdk8Compat.listOf(0.1, 0.3)));
        assertEquals(7.0, evaluate("mean", Jdk8Compat.listOf(7)));
        assertEquals((double) Long.MAX_VALUE, evaluate("mean", Jdk8Compat.listOf(Long.MAX_VALUE, Long.MAX_VALUE)));
        assertEquals(Double.MAX_VALUE, evaluate("mean", Jdk8Compat.listOf(Double.MAX_VALUE, Double.MAX_VALUE)));
        assertEquals(0.0, evaluate("mean", Jdk8Compat.listOf(Double.MAX_VALUE, -Double.MAX_VALUE)));
    }

    @Test
    public void concatenatesEmptyNumericAndBooleanSequencesAndRetainsNulls() {
        assertEquals(Jdk8Compat.listOf(), evaluate("concat_seq", Jdk8Compat.listOf(), Jdk8Compat.listOf()));
        assertEquals(Jdk8Compat.listOf(1, 1), evaluate("concat_seq", Jdk8Compat.listOf(), Jdk8Compat.listOf(1, 1)));
        assertEquals(Jdk8Compat.listOf(1, 1), evaluate("concat_seq", Jdk8Compat.listOf(1, 1), Jdk8Compat.listOf()));
        assertEquals(Jdk8Compat.<Object>listOf(1, 2L, 3.5), evaluate("concat_seq", Jdk8Compat.listOf(1), Jdk8Compat.<Object>listOf(2L, 3.5)));
        assertEquals(Arrays.asList(true, null, false),
                evaluate("concat_seq", Arrays.asList(true, null), Jdk8Compat.listOf(false)));
    }

    @Test
    public void infersTypesShapesAndUnionOfScopes() {
        for (DataType type : Jdk8Compat.listOf(DataType.INT, DataType.BIGINT, DataType.DOUBLE)) {
            Input seq = new Input(type, ValueShape.SEQUENCE);
            for (String name : Jdk8Compat.listOf("compare_smaller", "compare_greater")) {
                OperatorInference result = registry.infer(name, Jdk8Compat.<OperatorInputMetadata>listOf(seq,
                        new Input(DataType.DOUBLE, ValueShape.CANDIDATE_VECTOR, Jdk8Compat.setOf(EntityScope.ITEM))));
                assertInference(result, DataType.INT, ValueShape.SEQUENCE,
                        Jdk8Compat.setOf(EntityScope.USER, EntityScope.ITEM));
            }
            assertInference(registry.infer("calc_seq_sub", Jdk8Compat.<OperatorInputMetadata>listOf(seq)), type,
                    ValueShape.SEQUENCE, Jdk8Compat.setOf(EntityScope.USER));
            assertInference(registry.infer("mean", Jdk8Compat.<OperatorInputMetadata>listOf(seq)), DataType.DOUBLE,
                    ValueShape.SCALAR, Jdk8Compat.setOf(EntityScope.USER));
        }
        for (DataType type : Jdk8Compat.listOf(DataType.STRING, DataType.BOOLEAN, DataType.INT)) {
            assertEquals(type, registry.infer("concat_seq", Jdk8Compat.<OperatorInputMetadata>listOf(
                    new Input(type, ValueShape.SEQUENCE),
                    new Input(type, ValueShape.SEQUENCE))).outputType());
        }
        assertEquals(DataType.BIGINT, registry.infer("concat_seq", Jdk8Compat.<OperatorInputMetadata>listOf(
                new Input(DataType.INT, ValueShape.SEQUENCE), new Input(DataType.BIGINT, ValueShape.SEQUENCE))).outputType());
        assertEquals(DataType.DOUBLE, registry.infer("concat_seq", Jdk8Compat.<OperatorInputMetadata>listOf(
                new Input(DataType.BIGINT, ValueShape.SEQUENCE), new Input(DataType.DOUBLE, ValueShape.SEQUENCE))).outputType());
        assertEquals(DataType.UNKNOWN, registry.infer("calc_seq_sub",
                Jdk8Compat.<OperatorInputMetadata>listOf(new Input(DataType.OBJECT, ValueShape.SEQUENCE))).outputType());
    }

    @Test
    public void rejectsInvalidMetadataAndArityDuringInference() {
        Input numeric = new Input(DataType.INT, ValueShape.SEQUENCE);
        Input scalar = new Input(DataType.INT, ValueShape.SCALAR);
        for (String name : NAMES) {
            assertThrows(IllegalArgumentException.class,
                    () -> registry.infer(name, Jdk8Compat.<OperatorInputMetadata>listOf()));
            for (Input invalid : Jdk8Compat.listOf(scalar, new Input(DataType.INT, ValueShape.OBJECT),
                    new Input(DataType.INT, ValueShape.CANDIDATE_VECTOR),
                    new Input(DataType.EVENT_SEQUENCE, ValueShape.SEQUENCE))) {
                List<OperatorInputMetadata> inputs = name.startsWith("compare_")
                        ? Jdk8Compat.<OperatorInputMetadata>listOf(invalid, scalar)
                        : name.equals("concat_seq")
                                ? Jdk8Compat.<OperatorInputMetadata>listOf(invalid, numeric)
                                : Jdk8Compat.<OperatorInputMetadata>listOf(invalid);
                assertThrows(name, IllegalArgumentException.class, () -> registry.infer(name, inputs));
            }
        }
        for (String name : Jdk8Compat.listOf("compare_smaller", "compare_greater", "calc_seq_sub", "mean")) {
            for (DataType type : Jdk8Compat.listOf(DataType.STRING, DataType.BOOLEAN)) {
                Input invalid = new Input(type, ValueShape.SEQUENCE);
                assertThrows(IllegalArgumentException.class, () -> registry.infer(name,
                        name.startsWith("compare_")
                                ? Jdk8Compat.<OperatorInputMetadata>listOf(invalid, scalar)
                                : Jdk8Compat.<OperatorInputMetadata>listOf(invalid)));
            }
        }
        for (String name : Jdk8Compat.listOf("compare_smaller", "compare_greater")) {
            for (Input threshold : Jdk8Compat.listOf(numeric, new Input(DataType.STRING, ValueShape.SCALAR),
                    new Input(DataType.INT, ValueShape.INDEX))) {
                assertThrows(IllegalArgumentException.class,
                        () -> registry.infer(name, Jdk8Compat.<OperatorInputMetadata>listOf(numeric, threshold)));
            }
        }
        assertThrows(IllegalArgumentException.class,
                () -> registry.infer("concat_seq", Jdk8Compat.<OperatorInputMetadata>listOf(numeric, scalar)));
        assertThrows(IllegalArgumentException.class, () -> registry.infer("concat_seq",
                Jdk8Compat.<OperatorInputMetadata>listOf(numeric, new Input(DataType.STRING, ValueShape.SEQUENCE))));
    }

    @Test
    public void rejectsInvalidRuntimeInputsAndReportsNumericElementPositions() {
        for (String name : NAMES) {
            for (Object invalid : Arrays.<Object>asList(null, 1, "1", Jdk8Compat.mapOf("x", 1))) {
                assertThrows(name, IllegalArgumentException.class,
                        () -> evaluate(name, arguments(name, invalid, Jdk8Compat.listOf(1))));
            }
        }
        for (String name : Jdk8Compat.listOf("compare_smaller", "compare_greater", "calc_seq_sub", "mean")) {
            for (Object invalid : Arrays.<Object>asList(null, "2", true, Double.NaN, Double.POSITIVE_INFINITY,
                    Double.NEGATIVE_INFINITY, Jdk8Compat.listOf(1), Jdk8Compat.mapOf("x", 1))) {
                IllegalArgumentException error = assertThrows(name, IllegalArgumentException.class,
                        () -> evaluate(name, arguments(name, Arrays.<Object>asList(1, invalid), Jdk8Compat.listOf(1))));
                assertTrue(error.getMessage(), error.getMessage().contains("index 1"));
            }
        }
        for (String name : Jdk8Compat.listOf("compare_smaller", "compare_greater")) {
            for (Object threshold : Arrays.<Object>asList(null, "2", Jdk8Compat.listOf(2), Double.NaN)) {
                assertThrows(IllegalArgumentException.class, () -> evaluate(name, Jdk8Compat.listOf(), threshold));
            }
        }
        for (Object invalid : Jdk8Compat.<Object>listOf(1, Jdk8Compat.listOf("a"),
                Jdk8Compat.listOf(Jdk8Compat.mapOf("x", 1)), Jdk8Compat.listOf(Jdk8Compat.listOf(1)))) {
            assertThrows(IllegalArgumentException.class, () -> evaluate("concat_seq", Jdk8Compat.listOf(1), invalid));
        }
        assertThrows(IllegalArgumentException.class, () -> evaluate("mean", Jdk8Compat.listOf()));
        assertThrows(IllegalArgumentException.class, () -> evaluate("calc_seq_sub", Jdk8Compat.listOf("bad")));
        assertThrows(IllegalArgumentException.class,
                () -> evaluate("calc_seq_sub", Jdk8Compat.listOf(Long.MIN_VALUE, Long.MAX_VALUE)));
        assertThrows(IllegalArgumentException.class,
                () -> evaluate("calc_seq_sub", Jdk8Compat.listOf(-Double.MAX_VALUE, Double.MAX_VALUE)));
    }

    @Test
    public void supportsLogicalSequenceViewsAndBatchOrderInEveryDomain() {
        OperatorSequence view = view(Jdk8Compat.listOf(99, 19, 3, 7, 88), 1, 3, 2);
        List<Integer> logical = Jdk8Compat.listOf(19, 7, 3);
        for (String name : NAMES) {
            assertEquals(evaluate(name, arguments(name, logical, Jdk8Compat.listOf(2))),
                    evaluate(name, arguments(name, view, view(Jdk8Compat.listOf(100, 2), 1))));
            for (BatchDomain domain : BatchDomain.values()) {
                List<Object[]> rows = Jdk8Compat.listOf(arguments(name, view, Jdk8Compat.listOf(2)),
                        arguments(name, Jdk8Compat.listOf(5, 9), Jdk8Compat.listOf(1, 1)),
                        arguments(name, Jdk8Compat.listOf(3), Jdk8Compat.listOf()));
                List<BatchColumn> columns = new ArrayList<BatchColumn>();
                for (int arg = 0; arg < rows.get(0).length; arg++) {
                    List<Object> values = new ArrayList<Object>();
                    for (Object[] row : rows) values.add(row[arg]);
                    columns.add(new ListBatchColumn(values));
                }
                BatchOperatorResult batch = registry.evaluateBatch(name,
                        new BatchOperatorCall(new Layout(domain, rows.size()), columns));
                assertEquals(rows.size(), batch.values().size());
                for (int row = 0; row < rows.size(); row++) {
                    assertEquals(evaluate(name, rows.get(row)), batch.values().valueAt(row));
                }
            }
        }
    }

    @Test
    public void batchRecoveryKeepsHealthyRowsForEveryOperator() {
        for (String name : NAMES) {
            Object[] valid = arguments(name, TIMES, TIMES);
            List<BatchColumn> columns = new ArrayList<BatchColumn>();
            columns.add(new ListBatchColumn(Jdk8Compat.<Object>listOf(valid[0], "invalid", valid[0])));
            if (valid.length == 2) columns.add(new ListBatchColumn(Collections.nCopies(3, valid[1])));
            BatchOperatorResult batch = registry.evaluateBatchRecovering(name,
                    new BatchOperatorCall(new Layout(BatchDomain.OFFLINE_ROW, 3), columns));
            assertEquals(Jdk8Compat.setOf(1), batch.rowFailures().keySet());
            assertEquals(evaluate(name, valid), batch.values().valueAt(0));
            assertEquals(evaluate(name, valid), batch.values().valueAt(2));
        }
    }

    @Test
    public void executesNestedAndNamedExpressionsAndEmptyMeanFallbackThroughPublicApi() {
        String config = ""
                + "{\"feature_set_name\":\"sequence-statistics\",\"version\":\"1\",\"features\":[\n"
                + "  {\"name\":\"times\",\"type\":\"BIGINT\",\"definition_type\":\"BASE\",\n"
                + "   \"entity_scopes\":[\"USER\"],\"value_shape\":\"SEQUENCE\"},\n"
                + "  {\"name\":\"before\",\"type\":\"INT\",\"definition_type\":\"DERIVED\",\"value_shape\":\"SEQUENCE\",\n"
                + "   \"expression\":\"compare_smaller(times, 8)\"},\n"
                + "  {\"name\":\"after\",\"type\":\"INT\",\"definition_type\":\"DERIVED\",\"value_shape\":\"SEQUENCE\",\n"
                + "   \"expression\":\"compare_greater(sequence=times, value=8)\"},\n"
                + "  {\"name\":\"diffs\",\"type\":\"BIGINT\",\"definition_type\":\"DERIVED\",\"value_shape\":\"SEQUENCE\",\n"
                + "   \"expression\":\"calc_seq_sub(times)\",\"output_policy\":\"INTERNAL_ONLY\"},\n"
                + "  {\"name\":\"average\",\"type\":\"DOUBLE\",\"definition_type\":\"DERIVED\",\n"
                + "   \"expression\":\"mean(diffs)\",\"dft\":-1},\n"
                + "  {\"name\":\"nested\",\"type\":\"DOUBLE\",\"definition_type\":\"DERIVED\",\n"
                + "   \"expression\":\"mean(calc_seq_sub([1,3,5,7,9,12,19]))\"},\n"
                + "  {\"name\":\"decimal_diff\",\"type\":\"DOUBLE\",\"definition_type\":\"DERIVED\",\"value_shape\":\"SEQUENCE\",\n"
                + "   \"expression\":\"calc_seq_sub([0.1,0.3])\"},\n"
                + "  {\"name\":\"joined\",\"type\":\"STRING\",\"definition_type\":\"DERIVED\",\"value_shape\":\"SEQUENCE\",\n"
                + "   \"expression\":\"concat_seq(['a','b','c'], ['d','e','f','a'])\"},\n"
                + "  {\"name\":\"selected\",\"type\":\"BIGINT\",\"definition_type\":\"DERIVED\",\"value_shape\":\"SEQUENCE\",\n"
                + "   \"expression\":\"slice_by_indices(times, concat_seq(compare_smaller(times,8),compare_greater(times,8)))\"},\n"
                + "  {\"name\":\"view_diff\",\"type\":\"BIGINT\",\"definition_type\":\"DERIVED\",\"value_shape\":\"SEQUENCE\",\n"
                + "   \"expression\":\"calc_seq_sub(slice_by_indices(times,[6,3,1]))\",\"dft\":-1}\n"
                + "]}\n";
        FeatureDagEngine engine = FeatureDagEngine.init(config,
                InitOptions.builder().environment(ExecutionEnvironment.OFFLINE).build());
        Map<String, List<?>> result = engine.generate(new OfflineGenerateRequest(
                "example", Jdk8Compat.<String, List<?>>mapOf("times", TIMES))).featureValues();
        assertEquals(Jdk8Compat.listOf(0, 1, 2, 3), result.get("before"));
        assertEquals(Jdk8Compat.listOf(4, 5, 6), result.get("after"));
        assertEquals(Jdk8Compat.listOf(3.0), result.get("average"));
        assertEquals(Jdk8Compat.listOf(3.0), result.get("nested"));
        assertEquals(Jdk8Compat.listOf(0.2), result.get("decimal_diff"));
        assertEquals(Jdk8Compat.listOf("a", "b", "c", "d", "e", "f", "a"), result.get("joined"));
        assertEquals(Jdk8Compat.listOf(1L, 3L, 5L, 7L, 9L, 12L, 19L), result.get("selected"));
        assertEquals(Jdk8Compat.listOf(-12L, -4L), result.get("view_diff"));
        assertFalse(result.containsKey("diffs"));
        assertEquals(Jdk8Compat.listOf(-1.0), engine.generate(new OfflineGenerateRequest("empty",
                Jdk8Compat.<String, List<?>>mapOf("times", Jdk8Compat.<Object>listOf()))).featureValues().get("average"));
    }

    private Object evaluate(String name, Object... arguments) {
        return registry.evaluate(name, Arrays.asList(arguments));
    }

    private static Object[] arguments(String name, Object first, Object second) {
        if (name.startsWith("compare_")) return new Object[]{first, 8};
        if (name.equals("concat_seq")) return new Object[]{first, second};
        return new Object[]{first};
    }

    private static OperatorSequence view(List<?> source, int... indices) {
        return new OperatorSequence() {
            public int size() { return indices.length; }
            public Object elementAt(int index) { return source.get(indices[index]); }
            public OperatorSequence filterByColumn(String column, Object value) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static void assertInference(OperatorInference result, DataType type, ValueShape shape, Set<EntityScope> scopes) {
        assertEquals(type, result.outputType());
        assertEquals(shape, result.valueShape());
        assertEquals(scopes, result.entityScopes());
    }

    private static final class Input implements OperatorInputMetadata {
        private final DataType outputType;
        private final ValueShape valueShape;
        private final Set<EntityScope> entityScopes;

        private Input(DataType outputType, ValueShape valueShape, Set<EntityScope> entityScopes) {
            this.outputType = outputType;
            this.valueShape = valueShape;
            this.entityScopes = entityScopes;
        }

        private Input(DataType type, ValueShape shape) {
            this(type, shape, Jdk8Compat.setOf(EntityScope.USER));
        }

        @Override public DataType outputType() { return outputType; }
        @Override public ValueShape valueShape() { return valueShape; }
        @Override public Set<EntityScope> entityScopes() { return entityScopes; }
        @Override public String sourceFeatureName() { return null; }
    }

    private static final class Layout implements BatchLayout {
        private final BatchDomain domain;
        private final int rowCount;

        private Layout(BatchDomain domain, int rowCount) {
            this.domain = domain;
            this.rowCount = rowCount;
        }

        @Override public BatchDomain domain() { return domain; }
        @Override public int rowCount() { return rowCount; }
        @Override public int groupIndexAt(int row) { return -1; }
        @Override public int indexInGroupAt(int row) { return row; }
    }
}
