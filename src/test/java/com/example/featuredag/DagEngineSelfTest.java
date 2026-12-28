package com.example.featuredag;

import com.example.featuredag.api.FeatureValueCodecSelfTest;
import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.definition.OutputPolicy;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.demo.OfflineBatchOperatorsDemo;
import com.example.featuredag.demo.ScalarOperatorsDemo;
import com.example.featuredag.demo.SequenceOperatorsDemo;
import com.example.featuredag.expression.AstCall;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.operator.BatchColumn;
import com.example.featuredag.operator.BatchDomain;
import com.example.featuredag.operator.BatchKernelKind;
import com.example.featuredag.operator.BatchLayout;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorEvaluationException;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.ListBatchColumn;
import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.builtin.InitialBusinessOperators;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Dependency-free self test. Run with java -ea. */
public final class DagEngineSelfTest {
    private static final Set<String> NATIVE_BATCH_OPERATORS = new LinkedHashSet<String>(Arrays.asList(
            "find_indices", "find_indices_any", "count_distinct", "zip_concat", "intersection",
            "hit", "calc_delta_seq", "to_int", "to_bigint"));

    private DagEngineSelfTest() {}

    public static void main(String[] args) {
        FeatureValueCodecSelfTest.run();
        ModelFeatureSetInitialOperatorsSelfTest.run();
        testInitialOperatorRegistry();
        testInitialOperatorEvaluation();
        testInitialOperatorNativeBatchEquivalence();
        testNativeBatchFailureRow();
        testFindIndicesNativeBatchReusesSequenceScan();
        testInitialOperatorValidation();
        testInitialOperatorExpressionsBuildAndInfer();
        testInitialOperatorPublicApiDemos();
        testNativeBatchPerformanceDemo();
        testOperatorBatchComparisonDemo();
        testFeatureExpressionBatchComparisonDemo();
        System.out.println("All DAG engine self tests passed.");
    }

    private static void testInitialOperatorRegistry() {
        List<OperatorDefinition> definitions = InitialBusinessOperators.definitions();
        Set<String> names = definitions.stream()
                .map(OperatorDefinition::name)
                .collect(Collectors.toSet());

        Map<String, List<Integer>> arities = new LinkedHashMap<String, List<Integer>>();
        arities.put("discrete", Arrays.asList(2, 2));
        arities.put("log_base", Arrays.asList(3, 3));
        arities.put("slice_by_indices", Arrays.asList(2, 2));
        arities.put("find_indices", Arrays.asList(2, 2));
        arities.put("find_indices_any", Arrays.asList(2, 2));
        arities.put("compare_smaller", Arrays.asList(2, 2));
        arities.put("compare_greater", Arrays.asList(2, 2));
        arities.put("concat_seq", Arrays.asList(2, 2));
        arities.put("calc_seq_sub", Arrays.asList(1, 1));
        arities.put("mean", Arrays.asList(1, 1));
        arities.put("get_seq_length", Arrays.asList(1, 1));
        arities.put("first_element", Arrays.asList(1, 1));
        arities.put("count_distinct", Arrays.asList(1, 1));
        arities.put("zip_concat", Arrays.asList(2, Integer.MAX_VALUE));
        arities.put("concat", Arrays.asList(2, Integer.MAX_VALUE));
        arities.put("lower", Arrays.asList(1, 1));
        arities.put("append", Arrays.asList(2, 2));
        arities.put("intersection", Arrays.asList(2, 2));
        arities.put("join", Arrays.asList(1, 2));
        arities.put("list_concat", Arrays.asList(2, 3));
        arities.put("hit", Arrays.asList(2, 2));
        arities.put("group_count_concat", Arrays.asList(1, 2));
        arities.put("calc_delta_seq", Arrays.asList(2, 3));
        arities.put("to_int", Arrays.asList(1, 1));
        arities.put("to_bigint", Arrays.asList(1, 1));
        arities.put("date_format", Arrays.asList(2, 3));
        arities.put("min", Arrays.asList(2, Integer.MAX_VALUE));
        arities.put("max", Arrays.asList(2, Integer.MAX_VALUE));
        arities.put("add", Arrays.asList(2, 2));
        arities.put("sub", Arrays.asList(2, 2));
        arities.put("mul", Arrays.asList(2, 2));
        arities.put("div", Arrays.asList(2, 2));

        assert definitions.size() == arities.size()
                : "Expected " + arities.size() + " operators, got " + definitions.size();
        assert names.equals(arities.keySet()) : names;
        assert names.containsAll(NATIVE_BATCH_OPERATORS) : NATIVE_BATCH_OPERATORS;
        assert definitions.stream()
                .map(OperatorDefinition::getClass)
                .collect(Collectors.toSet())
                .size() == definitions.size()
                : "Each operator must have its own implementation class";

        OperatorRegistry registry = OperatorRegistry.standard();
        for (String name : arities.keySet()) {
            OperatorDefinition definition = registry.require(name);
            assert definition.minArguments() == arities.get(name).get(0)
                    : name + " min arity=" + definition.minArguments();
            assert definition.maxArguments() == arities.get(name).get(1)
                    : name + " max arity=" + definition.maxArguments();
            BatchKernelKind expectedKernel = NATIVE_BATCH_OPERATORS.contains(name)
                    ? BatchKernelKind.NATIVE : BatchKernelKind.SCALAR_ADAPTER;
            assert registry.batchKernelKind(name) == expectedKernel
                    : name + " batch kernel kind=" + registry.batchKernelKind(name);
        }
    }

    private static void testInitialOperatorEvaluation() {
        OperatorRegistry registry = OperatorRegistry.standard();

        assert registry.evaluate(
                "discrete", Jdk8Compat.<Object>listOf(16, Jdk8Compat.listOf(1, 10, 100)))
                .equals(2);
        assert Math.abs(((Number) registry.evaluate(
                "log_base", Jdk8Compat.<Object>listOf(8, 2, 1000)))
                .doubleValue() - 3.0) < 1e-9;
        assert registry.evaluate(
                "slice_by_indices",
                Jdk8Compat.<Object>listOf(
                        Jdk8Compat.listOf("a1", "a2", "a3", "a4"),
                        Jdk8Compat.listOf(1, 3)))
                .equals(Jdk8Compat.listOf("a2", "a4"));
        assert registry.evaluate(
                "find_indices",
                Jdk8Compat.<Object>listOf(Jdk8Compat.listOf("a1", "a2", "a3", "a3"), "a3"))
                .equals(Jdk8Compat.listOf(2, 3));
        assert registry.evaluate(
                "get_seq_length",
                Jdk8Compat.<Object>listOf(Jdk8Compat.listOf("a1", "a2", "a3")))
                .equals(3);
        assert registry.evaluate(
                "count_distinct",
                Jdk8Compat.<Object>listOf(Jdk8Compat.listOf("a1", "a2", "a1")))
                .equals(2);
        assert registry.evaluate(
                "zip_concat",
                Jdk8Compat.<Object>listOf(
                        Jdk8Compat.listOf("a1", "a2"), Jdk8Compat.listOf("b1", "b2")))
                .equals(Jdk8Compat.listOf("a1#b1", "a2#b2"));
        assert registry.evaluate(
                "calc_delta_seq",
                Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(2, 5, 9), 10))
                .equals(Jdk8Compat.listOf(8.0, 5.0, 1.0));
    }

    private static void testInitialOperatorNativeBatchEquivalence() {
        // 保留原生 Batch 的 4 个算子：显式 NATIVE 内核与 Single 逐行等价
        List<NativeBatchCase> nativeCases = Jdk8Compat.listOf(
                new NativeBatchCase("find_indices", Jdk8Compat.listOf(
                        batchRow(Jdk8Compat.listOf("a", "b", "a"), "a"),
                        batchRow(Jdk8Compat.listOf("x", "y", "x"), "y"))),
                new NativeBatchCase("count_distinct", Jdk8Compat.listOf(
                        batchRow(Jdk8Compat.listOf("a", "b", "a")),
                        batchRow(Jdk8Compat.listOf("x", "x", "x")))),
                new NativeBatchCase("zip_concat", Jdk8Compat.listOf(
                        batchRow(Jdk8Compat.listOf("a", "b"), Jdk8Compat.listOf("1", "2")),
                        batchRow(Jdk8Compat.listOf("x", "y"), Jdk8Compat.listOf("3", "4")))),
                new NativeBatchCase("calc_delta_seq", Jdk8Compat.listOf(
                        batchRow(Jdk8Compat.listOf(2.0, 5.0), 10.0),
                        batchRow(Jdk8Compat.listOf(10.0, 8.0), 5.0))));
        // 移除原生 Batch 的 4 个算子：注册路由自动走标量适配器，仍须与 Single 等价
        List<NativeBatchCase> adapterCases = Jdk8Compat.listOf(
                new NativeBatchCase("discrete", Jdk8Compat.listOf(
                        batchRow(16.0, Jdk8Compat.listOf(0, 10, 100)),
                        batchRow(150.0, Jdk8Compat.listOf(0, 10, 100)))),
                new NativeBatchCase("log_base", Jdk8Compat.listOf(
                        batchRow(8.0, 2.0, 1024.0),
                        batchRow(32.0, 2.0, 1024.0))),
                new NativeBatchCase("slice_by_indices", Jdk8Compat.listOf(
                        batchRow(Jdk8Compat.listOf("a", "b", "c"), Jdk8Compat.listOf(0, 2)),
                        batchRow(Jdk8Compat.listOf("x", "y", "z"), Jdk8Compat.listOf(1, 2)))),
                new NativeBatchCase("get_seq_length", Jdk8Compat.listOf(
                        batchRow(Jdk8Compat.listOf("a", "b")),
                        batchRow(Jdk8Compat.listOf("x", "y", "z")))));

        OperatorRegistry registry = OperatorRegistry.standard();
        for (NativeBatchCase batchCase : nativeCases) {
            assert registry.batchKernelKind(batchCase.operatorName())
                    == BatchKernelKind.NATIVE : batchCase.operatorName();
            BatchOperatorCall call = batchCall(batchCase.rows(), BatchDomain.OFFLINE_ROW);
            BatchOperatorResult result = registry.evaluateBatch(
                    batchCase.operatorName(), call, BatchKernelKind.NATIVE);
            assertEquivalentToSingle(registry, batchCase, result);
        }
        for (NativeBatchCase batchCase : adapterCases) {
            assert registry.batchKernelKind(batchCase.operatorName())
                    == BatchKernelKind.SCALAR_ADAPTER : batchCase.operatorName();
            BatchOperatorCall call = batchCall(batchCase.rows(), BatchDomain.OFFLINE_ROW);
            BatchOperatorResult result = registry.evaluateBatch(batchCase.operatorName(), call);
            assertEquivalentToSingle(registry, batchCase, result);
        }
    }

    private static void assertEquivalentToSingle(
            OperatorRegistry registry,
            NativeBatchCase batchCase,
            BatchOperatorResult result) {
        assert result.values().size() == batchCase.rows().size();
        for (int row = 0; row < batchCase.rows().size(); row++) {
            Object expected = registry.evaluate(
                    batchCase.operatorName(), batchCase.rows().get(row));
            assert expected.equals(result.values().valueAt(row))
                    : batchCase.operatorName() + " row=" + row;
        }
    }

    private static void testNativeBatchFailureRow() {
        OperatorRegistry registry = OperatorRegistry.standard();
        // calc_delta_seq 保留原生 Batch，第 2 行 base 非有限数触发失败行定位
        BatchOperatorCall call = batchCall(Jdk8Compat.listOf(
                batchRow(Jdk8Compat.listOf(2.0, 5.0), 10.0),
                batchRow(Jdk8Compat.listOf(1.0), Double.NaN),
                batchRow(Jdk8Compat.listOf(10.0, 8.0), 5.0)), BatchDomain.OFFLINE_ROW);
        BatchOperatorEvaluationException failure = expectThrows(
                BatchOperatorEvaluationException.class,
                () -> registry.evaluateBatch(
                        "calc_delta_seq", call, BatchKernelKind.NATIVE));
        assert failure.rowIndex() == 1 : failure.rowIndex();
        assert failure.getMessage().contains("finite") : failure.getMessage();
    }

    private static void testFindIndicesNativeBatchReusesSequenceScan() {
        CountingList<String> sequence = new CountingList<>(Jdk8Compat.listOf("a", "b", "a", "c"));
        BatchOperatorCall call = batchCall(Jdk8Compat.listOf(
                batchRow(sequence, "a"),
                batchRow(sequence, "b"),
                batchRow(sequence, "a"),
                batchRow(sequence, "c")), BatchDomain.ONLINE_CANDIDATE);

        BatchOperatorResult result = OperatorRegistry.standard().evaluateBatch(
                "find_indices", call, BatchKernelKind.NATIVE);
        List<List<Integer>> expected = Jdk8Compat.listOf(
                Jdk8Compat.listOf(0, 2),
                Jdk8Compat.listOf(1),
                Jdk8Compat.listOf(0, 2),
                Jdk8Compat.listOf(3));
        for (int row = 0; row < expected.size(); row++) {
            assert expected.get(row).equals(result.values().valueAt(row)) : row;
        }
        assert sequence.getCount() == sequence.size() * 2
                : "Expected one scan per group, getCount=" + sequence.getCount();
    }

    private static BatchOperatorCall batchCall(
            List<List<Object>> rows,
            BatchDomain domain) {
        int argumentCount = rows.get(0).size();
        List<BatchColumn> columns = new ArrayList<>();
        for (int argument = 0; argument < argumentCount; argument++) {
            List<Object> values = new ArrayList<>();
            for (List<Object> row : rows) values.add(row.get(argument));
            columns.add(new ListBatchColumn(values));
        }
        return new BatchOperatorCall(
                new FixedBatchLayout(domain, rows.size()), columns);
    }

    private static List<Object> batchRow(Object... values) {
        return new ArrayList<>(Arrays.asList(values));
    }

    private static void testInitialOperatorValidation() {
        OperatorRegistry registry = OperatorRegistry.standard();

        IllegalArgumentException invalidBase = expectThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate("log_base", Jdk8Compat.<Object>listOf(8, 1, 1000)));
        assert invalidBase.getMessage().contains("base") : invalidBase.getMessage();

        IllegalArgumentException unorderedBoundaries = expectThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate(
                        "discrete",
                        Jdk8Compat.<Object>listOf(16, Jdk8Compat.listOf(1, 100, 10))));
        assert unorderedBoundaries.getMessage().contains("strictly increasing")
                : unorderedBoundaries.getMessage();

        IllegalArgumentException unequalZipLengths = expectThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate(
                        "zip_concat",
                        Jdk8Compat.<Object>listOf(
                                Jdk8Compat.listOf("a1"), Jdk8Compat.listOf("b1", "b2"))));
        assert unequalZipLengths.getMessage().contains("equal length")
                : unequalZipLengths.getMessage();
    }

    private static void testInitialOperatorExpressionsBuildAndInfer() {
        List<OperatorCase> cases = Jdk8Compat.listOf(
                new OperatorCase("discrete", "discrete(a, [1, 10, 100])",
                        DataType.INT, ValueShape.SCALAR),
                new OperatorCase("log_base", "log_base(a, 2, 1000)",
                        DataType.DOUBLE, ValueShape.SCALAR),
                new OperatorCase("slice_by_indices", "slice_by_indices(seq, [0])",
                        DataType.EVENT_SEQUENCE, ValueShape.SEQUENCE),
                new OperatorCase("find_indices", "find_indices(seq, a)",
                        DataType.INT, ValueShape.SEQUENCE),
                new OperatorCase("get_seq_length", "get_seq_length(seq)",
                        DataType.INT, ValueShape.SCALAR),
                new OperatorCase("count_distinct", "count_distinct(seq)",
                        DataType.INT, ValueShape.SCALAR),
                new OperatorCase("zip_concat", "zip_concat(str_seq, str_seq)",
                        DataType.STRING, ValueShape.SEQUENCE),
                new OperatorCase("calc_delta_seq", "calc_delta_seq(num_seq, a)",
                        DataType.DOUBLE, ValueShape.SEQUENCE));

        OperatorRegistry registry = OperatorRegistry.standard();
        ExpressionParser parser = new ExpressionParser();
        List<FeatureDefinition> definitions = new ArrayList<>(Jdk8Compat.listOf(
                FeatureDefinition.raw("a", DataType.DOUBLE, EntityScope.ITEM, 1.0),
                FeatureDefinition.raw("seq", DataType.EVENT_SEQUENCE, EntityScope.USER, null),
                FeatureDefinition.builder()
                        .name("str_seq")
                        .role(com.example.featuredag.definition.FeatureRole.RAW)
                        .dataType(DataType.STRING)
                        .addEntityScope(EntityScope.USER)
                        .sourceBinding("str_seq")
                        .declaredValueShape(ValueShape.SEQUENCE)
                        .build(),
                FeatureDefinition.builder()
                        .name("num_seq")
                        .role(com.example.featuredag.definition.FeatureRole.RAW)
                        .dataType(DataType.DOUBLE)
                        .addEntityScope(EntityScope.USER)
                        .sourceBinding("num_seq")
                        .declaredValueShape(ValueShape.SEQUENCE)
                        .build()));
        Set<String> targets = new LinkedHashSet<>();
        Map<String, OperatorCase> casesByFeature = new LinkedHashMap<>();

        for (int index = 0; index < cases.size(); index++) {
            OperatorCase operatorCase = cases.get(index);
            AstCall parsed = (AstCall) parser.parse(operatorCase.expression());
            assert parsed.functionName().equals(operatorCase.operatorName())
                    : operatorCase.expression();
            registry.require(parsed.functionName());

            String featureName = "initial_operator_" + (index + 1);
            definitions.add(FeatureDefinition.builder()
                    .name(featureName)
                    .dataType(DataType.UNKNOWN)
                    .expressionContent(operatorCase.expression())
                    .outputPolicy(OutputPolicy.OUTPUT)
                    .build());
            targets.add(featureName);
            casesByFeature.put(featureName, operatorCase);
        }

        LogicalDag dag = new LogicalDagBuilder(parser, registry).build(definitions, targets);
        assert casesByFeature.size() == 8 : casesByFeature.keySet();
        for (Map.Entry<String, OperatorCase> entry : casesByFeature.entrySet()) {
            OperatorCase operatorCase = entry.getValue();
            assert dag.featureOutput(entry.getKey()).outputType() == operatorCase.outputType()
                    : entry.getKey() + " type=" + dag.featureOutput(entry.getKey()).outputType();
            assert dag.featureOutput(entry.getKey()).valueShape() == operatorCase.valueShape()
                    : entry.getKey() + " shape=" + dag.featureOutput(entry.getKey()).valueShape();
        }
    }

    private static void testInitialOperatorPublicApiDemos() {
        ScalarOperatorsDemo.run();
        SequenceOperatorsDemo.run();
        OfflineBatchOperatorsDemo.run();
    }

    private static void testNativeBatchPerformanceDemo() {
        try {
            Class<?> demo = Class.forName(
                    "com.example.featuredag.demo.NativeBatchPerformanceDemo");
            demo.getMethod("runSmokeTest").invoke(null);
        } catch (ClassNotFoundException error) {
            throw new AssertionError("Native Batch performance demo is missing", error);
        } catch (ReflectiveOperationException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new AssertionError(
                    "Native Batch performance demo failed",
                    cause == null ? error : cause);
        }
    }

    private static void testOperatorBatchComparisonDemo() {
        try {
            Class<?> demo = Class.forName(
                    "com.example.featuredag.demo.OperatorBatchComparisonDemo");
            demo.getMethod("runSmokeTest").invoke(null);
        } catch (ClassNotFoundException error) {
            throw new AssertionError("Operator Batch comparison demo is missing", error);
        } catch (ReflectiveOperationException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new AssertionError(
                    "Operator Batch comparison demo failed",
                    cause == null ? error : cause);
        }
    }

    private static void testFeatureExpressionBatchComparisonDemo() {
        try {
            Class<?> demo = Class.forName(
                    "com.example.featuredag.demo.FeatureExpressionBatchComparisonDemo");
            demo.getMethod("runSmokeTest").invoke(null);
        } catch (ClassNotFoundException error) {
            throw new AssertionError(
                    "Feature expression batch comparison demo is missing", error);
        } catch (ReflectiveOperationException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new AssertionError(
                    "Feature expression batch comparison demo failed",
                    cause == null ? error : cause);
        }
    }

    private static <T extends Throwable> T expectThrows(
            Class<T> expectedType,
            ThrowingRunnable runnable) {
        try {
            runnable.run();
        } catch (Throwable failure) {
            if (expectedType.isInstance(failure)) {
                return expectedType.cast(failure);
            }
            throw new AssertionError(
                    "Expected " + expectedType.getName() + " but got " + failure, failure);
        }
        throw new AssertionError("Expected " + expectedType.getName());
    }

    private static final class OperatorCase {
        private final String operatorName;
        private final String expression;
        private final DataType outputType;
        private final ValueShape valueShape;

        private OperatorCase(
                String operatorName,
                String expression,
                DataType outputType,
                ValueShape valueShape) {
            this.operatorName = operatorName;
            this.expression = expression;
            this.outputType = outputType;
            this.valueShape = valueShape;
        }

        private String operatorName() { return operatorName; }
        private String expression() { return expression; }
        private DataType outputType() { return outputType; }
        private ValueShape valueShape() { return valueShape; }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof OperatorCase)) return false;
            OperatorCase that = (OperatorCase) other;
            return Objects.equals(operatorName, that.operatorName)
                    && Objects.equals(expression, that.expression)
                    && outputType == that.outputType
                    && valueShape == that.valueShape;
        }

        @Override
        public int hashCode() {
            return Objects.hash(operatorName, expression, outputType, valueShape);
        }

        @Override
        public String toString() {
            return "OperatorCase[operatorName=" + operatorName
                    + ", expression=" + expression
                    + ", outputType=" + outputType
                    + ", valueShape=" + valueShape + "]";
        }
    }

    private static final class NativeBatchCase {
        private final String operatorName;
        private final List<List<Object>> rows;

        private NativeBatchCase(String operatorName, List<List<Object>> rows) {
            this.operatorName = operatorName;
            this.rows = rows;
        }

        private String operatorName() { return operatorName; }
        private List<List<Object>> rows() { return rows; }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof NativeBatchCase)) return false;
            NativeBatchCase that = (NativeBatchCase) other;
            return Objects.equals(operatorName, that.operatorName)
                    && Objects.equals(rows, that.rows);
        }

        @Override
        public int hashCode() {
            return Objects.hash(operatorName, rows);
        }

        @Override
        public String toString() {
            return "NativeBatchCase[operatorName=" + operatorName + ", rows=" + rows + "]";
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
        public BatchDomain domain() { return domain; }

        @Override
        public int rowCount() { return rowCount; }

        @Override
        public int groupIndexAt(int rowIndex) {
            return domain == BatchDomain.ONLINE_CANDIDATE ? rowIndex / 2 : -1;
        }

        @Override
        public int indexInGroupAt(int rowIndex) {
            return domain == BatchDomain.ONLINE_CANDIDATE ? rowIndex % 2 : rowIndex;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof FixedBatchLayout)) return false;
            FixedBatchLayout that = (FixedBatchLayout) other;
            return domain == that.domain && rowCount == that.rowCount;
        }

        @Override
        public int hashCode() {
            return Objects.hash(domain, rowCount);
        }

        @Override
        public String toString() {
            return "FixedBatchLayout[domain=" + domain + ", rowCount=" + rowCount + "]";
        }
    }

    private static final class CountingList<E> extends AbstractList<E> {
        private final List<E> values;
        private int getCount;

        private CountingList(List<E> values) {
            this.values = values;
        }

        @Override
        public E get(int index) {
            getCount++;
            return values.get(index);
        }

        @Override
        public int size() {
            return values.size();
        }

        private int getCount() {
            return getCount;
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Throwable;
    }
}
