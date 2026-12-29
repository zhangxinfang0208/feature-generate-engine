package com.example.featuredag.api;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.definition.FeatureRole;
import com.example.featuredag.definition.OutputPolicy;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.PhysicalPlan;
import com.example.featuredag.physical.PhysicalPlanner;
import com.example.featuredag.planning.LogicalDagOptimizer;
import com.example.featuredag.runtime.DagRuntime;
import com.example.featuredag.runtime.ExecutionContext;
import com.example.featuredag.runtime.ExecutionResult;
import com.example.featuredag.runtime.OfflineBatchValue;
import com.example.featuredag.runtime.PhysicalExecutorRegistry;
import com.example.featuredag.runtime.SequenceIndexRegistry;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** 覆盖候选向量内序列数值宽化一致性与缺失传播下 RAW 默认值边界。 */
public class CandidateWideningAndMissingFallbackTest {
    private static final String WIDENING_CONFIG =
            "{\"feature_set_name\":\"widening-seq\",\"version\":\"1\",\"features\":["
                    + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},"
                    + "{\"name\":\"x_big\",\"definition_type\":\"BASE\",\"type\":\"BIGINT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},"
                    + "{\"name\":\"x_scalar\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"entity_scopes\":[\"ITEM\"]},"
                    + "{\"name\":\"w\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\",\"value_shape\":\"SEQUENCE\",\"expression\":\"x\",\"dft\":-1.0},"
                    + "{\"name\":\"w_big\",\"definition_type\":\"DERIVED\",\"type\":\"BIGINT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"x\"},"
                    + "{\"name\":\"w_from_big\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\",\"value_shape\":\"SEQUENCE\",\"expression\":\"x_big\"},"
                    + "{\"name\":\"w_scalar\",\"definition_type\":\"DERIVED\",\"type\":\"DOUBLE\",\"expression\":\"x_scalar\"},"
                    + "{\"name\":\"idx\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"find_indices(w,1.0)\",\"dft\":-9},"
                    + "{\"name\":\"idx_from_big\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"find_indices(w_from_big,1.0)\"}"
                    + "]}";

    private static final String MISSING_PROPAGATION_ITEM_CONFIG =
            "{\"feature_set_name\":\"missing-raw-item\",\"version\":\"1\",\"features\":["
                    + "{\"name\":\"s\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"],\"dft\":\"BASE\"},"
                    + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\"expression\":\"concat(s,s)\",\"dft\":\"OUT\"},"
                    + "{\"name\":\"lowered\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\"expression\":\"lower(s)\",\"dft\":\"LOWER_OUT\"}"
                    + "]}";

    private static final String MISSING_PROPAGATION_USER_CONFIG =
            "{\"feature_set_name\":\"missing-raw-user\",\"version\":\"1\",\"features\":["
                    + "{\"name\":\"s\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"USER\"],\"dft\":\"BASE\"},"
                    + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\"expression\":\"concat(s,s)\",\"dft\":\"OUT\"},"
                    + "{\"name\":\"lowered\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\"expression\":\"lower(s)\",\"dft\":\"LOWER_OUT\"}"
                    + "]}";

    @Test
    public void candidateVectorSequenceWideningMatchesGroupedBatchAcrossAllOnlineEntries() {
        FeatureDagEngine online = FeatureDagEngine.init(
                WIDENING_CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).planId("widen-online").build());
        FeatureDagEngine offline = FeatureDagEngine.init(
                WIDENING_CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.OFFLINE).planId("widen-offline").build());

        Map<String, List<?>> cand0 = new LinkedHashMap<String, List<?>>();
        cand0.put("x", Arrays.<Object>asList(1, 2, 1));
        cand0.put("x_big", Arrays.<Object>asList(1L, 3L, 1L));
        cand0.put("x_scalar", Collections.<Object>singletonList(5));

        Map<String, List<?>> cand1 = new LinkedHashMap<String, List<?>>();
        cand1.put("x", Collections.<Object>emptyList());
        cand1.put("x_big", Arrays.<Object>asList(2L, 1L));
        cand1.put("x_scalar", Collections.<Object>singletonList(6));

        List<Map<String, List<?>>> candidates = Arrays.asList(cand0, cand1);

        GenerateResult singleResult = online.generate(
                new OnlineGenerateRequest("req-single", Collections.<String, List<?>>emptyMap(), candidates));

        Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>();
        columns.put("x", Arrays.<Object>asList(Arrays.<Object>asList(1, 2, 1), Collections.emptyList()));
        columns.put("x_big", Arrays.<Object>asList(Arrays.<Object>asList(1L, 3L, 1L), Arrays.<Object>asList(2L, 1L)));
        columns.put("x_scalar", Arrays.<Object>asList(5, 6));
        OnlineColumnarGenerateRequest columnarRequest = OnlineColumnarGenerateRequest.borrowed(
                "req-columnar",
                Collections.<String, List<?>>emptyMap(),
                Arrays.asList("c0", "c1"),
                columns);
        GenerateResult columnarResult = online.generateColumnar(columnarRequest);
        OnlineColumnarGenerateResult columnarOut = online.generateColumnarResult(columnarRequest);

        OnlineBatchGenerateResult batchResult = online.generateBatch(new OnlineBatchGenerateRequest(
                "req-batch",
                Collections.singletonList(new OnlineRequestGroup(
                        "g0", Collections.<String, List<?>>emptyMap(), candidates))));
        OfflineBatchGenerateResult offlineBatch = offline.generateBatch(
                new OfflineBatchGenerateRequest("req-off-batch", candidates));

        List<Map<String, List<?>>> expectedRows = batchResult.groupResults().get(0).candidateFeatureValues();
        assertEquals(expectedRows, singleResult.candidateFeatureValues());
        assertEquals(expectedRows, columnarResult.candidateFeatureValues());
        assertEquals(expectedRows, offlineBatch.rows());

        assertEquals(Arrays.<Object>asList(1.0, 2.0, 1.0), singleResult.candidateFeatureValues().get(0).get("w"));
        assertTrue(singleResult.candidateFeatureValues().get(0).get("w").get(0) instanceof Double);
        assertEquals(Arrays.<Object>asList(1L, 2L, 1L), singleResult.candidateFeatureValues().get(0).get("w_big"));
        assertTrue(singleResult.candidateFeatureValues().get(0).get("w_big").get(0) instanceof Long);
        assertEquals(Arrays.<Object>asList(1.0, 3.0, 1.0), singleResult.candidateFeatureValues().get(0).get("w_from_big"));
        assertEquals(Collections.<Object>singletonList(5.0), singleResult.candidateFeatureValues().get(0).get("w_scalar"));
        assertEquals(Arrays.<Object>asList(0, 2), singleResult.candidateFeatureValues().get(0).get("idx"));
        assertEquals(Arrays.<Object>asList(0, 2), singleResult.candidateFeatureValues().get(0).get("idx_from_big"));
        assertEquals(Collections.<Object>singletonList(1), singleResult.candidateFeatureValues().get(1).get("idx_from_big"));

        assertEquals(
                Arrays.<Object>asList(Arrays.<Object>asList(0, 2), Collections.<Object>singletonList(-9)),
                columnarOut.candidateFeatureColumns().get("idx"));
        assertEquals(
                Arrays.<Object>asList(Arrays.<Object>asList(1L, 2L, 1L), Collections.emptyList()),
                columnarOut.candidateFeatureColumns().get("w_big"));
    }

    @Test
    public void candidateVectorWideningWithMissingAndEmptySequenceMatchesGroupedBatch() {
        FeatureDagEngine online = FeatureDagEngine.init(
                WIDENING_CONFIG,
                InitOptions.builder()
                        .environment(ExecutionEnvironment.ONLINE)
                        .propagateMissingInputs(true)
                        .targetFeatures(Collections.singleton("idx"))
                        .build());

        Map<String, List<?>> cand0 = Collections.<String, List<?>>singletonMap("x", Arrays.<Object>asList(1, 2, 1));
        Map<String, List<?>> cand1 = Collections.<String, List<?>>singletonMap("x", Collections.emptyList());
        Map<String, List<?>> cand2 = Collections.<String, List<?>>emptyMap();
        List<Map<String, List<?>>> candidates = Arrays.asList(cand0, cand1, cand2);

        GenerateResult single = online.generate(
                new OnlineGenerateRequest("s", Collections.<String, List<?>>emptyMap(), candidates));
        Map<String, List<?>> cols = Collections.<String, List<?>>singletonMap(
                "x", Arrays.<Object>asList(Arrays.<Object>asList(1, 2, 1), Collections.emptyList(), null));
        GenerateResult columnar = online.generateColumnar(
                new OnlineColumnarGenerateRequest("c", Collections.<String, List<?>>emptyMap(),
                        Arrays.asList("a", "b", "c"), cols));
        OnlineBatchGenerateResult grouped = online.generateBatch(new OnlineBatchGenerateRequest(
                "g", Collections.singletonList(new OnlineRequestGroup("g0",
                        Collections.<String, List<?>>emptyMap(), candidates))));

        List<Map<String, List<?>>> expected = grouped.groupResults().get(0).candidateFeatureValues();
        assertEquals(expected, single.candidateFeatureValues());
        assertEquals(expected, columnar.candidateFeatureValues());
        assertEquals(Arrays.<Object>asList(0, 2), single.candidateFeatureValues().get(0).get("idx"));
        assertEquals(Collections.emptyList(), single.candidateFeatureValues().get(1).get("idx"));
        assertEquals(Collections.<Object>singletonList(-9), single.candidateFeatureValues().get(2).get("idx"));
    }

    @Test
    public void propagateMissingInputsAppliesRawDefaultOnlyToMissingRowsAndPreservesDerivedFallback() {
        FeatureDagEngine offline = FeatureDagEngine.init(
                MISSING_PROPAGATION_USER_CONFIG,
                InitOptions.builder()
                        .environment(ExecutionEnvironment.OFFLINE)
                        .propagateMissingInputs(true)
                        .build());
        FeatureDagEngine onlineItem = FeatureDagEngine.init(
                MISSING_PROPAGATION_ITEM_CONFIG,
                InitOptions.builder()
                        .environment(ExecutionEnvironment.ONLINE)
                        .propagateMissingInputs(true)
                        .build());
        FeatureDagEngine onlineUser = FeatureDagEngine.init(
                MISSING_PROPAGATION_USER_CONFIG,
                InitOptions.builder()
                        .environment(ExecutionEnvironment.ONLINE)
                        .propagateMissingInputs(true)
                        .build());

        Map<String, List<?>> emptyRow = Collections.<String, List<?>>singletonMap("s", Collections.<Object>singletonList(""));
        Map<String, List<?>> missingRow = Collections.<String, List<?>>emptyMap();
        Map<String, List<?>> normalRow = Collections.<String, List<?>>singletonMap("s", Collections.<Object>singletonList("AB"));

        // Offline batch: empty string + missing key
        OfflineBatchGenerateResult offlineBatch = offline.generateBatch(
                new OfflineBatchGenerateRequest("off-batch", Arrays.asList(emptyRow, missingRow, normalRow)));
        assertEquals(Collections.<Object>singletonList("#"), offlineBatch.rows().get(0).get("out"));
        assertEquals(Collections.<Object>singletonList("OUT"), offlineBatch.rows().get(1).get("out"));
        assertEquals(Collections.<Object>singletonList("AB#AB"), offlineBatch.rows().get(2).get("out"));
        // 衍生空串回退保留：lower("") -> ""，仍由衍生 dft 替换；非空 "AB" -> "ab"
        assertEquals(Collections.<Object>singletonList("LOWER_OUT"), offlineBatch.rows().get(0).get("lowered"));
        assertEquals(Collections.<Object>singletonList("LOWER_OUT"), offlineBatch.rows().get(1).get("lowered"));
        assertEquals(Collections.<Object>singletonList("ab"), offlineBatch.rows().get(2).get("lowered"));

        // Online single request (ITEM scope)
        GenerateResult onlineSingle = onlineItem.generate(new OnlineGenerateRequest(
                "on-single", Collections.<String, List<?>>emptyMap(), Arrays.asList(emptyRow, missingRow)));
        assertEquals(Collections.<Object>singletonList("#"), onlineSingle.candidateFeatureValues().get(0).get("out"));
        assertEquals(Collections.<Object>singletonList("OUT"), onlineSingle.candidateFeatureValues().get(1).get("out"));
        assertEquals(Collections.<Object>singletonList("LOWER_OUT"), onlineSingle.candidateFeatureValues().get(0).get("lowered"));
        assertEquals(Collections.<Object>singletonList("LOWER_OUT"), onlineSingle.candidateFeatureValues().get(1).get("lowered"));

        // Online columnar (both row & column outputs)
        OnlineColumnarGenerateRequest columnarReq = OnlineColumnarGenerateRequest.borrowed(
                "on-col",
                Collections.<String, List<?>>emptyMap(),
                Arrays.asList("c0", "c1"),
                Collections.<String, List<?>>singletonMap("s", Arrays.<Object>asList("", null)));
        GenerateResult columnarRows = onlineItem.generateColumnar(columnarReq);
        assertEquals(onlineSingle.candidateFeatureValues(), columnarRows.candidateFeatureValues());
        OnlineColumnarGenerateResult columnarCols = onlineItem.generateColumnarResult(columnarReq);
        assertEquals(Arrays.<Object>asList("#", "OUT"), columnarCols.candidateFeatureColumns().get("out"));
        assertEquals(Arrays.<Object>asList("LOWER_OUT", "LOWER_OUT"), columnarCols.candidateFeatureColumns().get("lowered"));

        // Online grouped batch (ITEM scope)
        OnlineBatchGenerateResult groupedItem = onlineItem.generateBatch(new OnlineBatchGenerateRequest(
                "on-grp-item",
                Collections.singletonList(new OnlineRequestGroup(
                        "g0", Collections.<String, List<?>>emptyMap(), Arrays.asList(emptyRow, missingRow)))));
        assertEquals(onlineSingle.candidateFeatureValues(), groupedItem.groupResults().get(0).candidateFeatureValues());

        // Online grouped batch (USER scope, RequestBatchValue)
        OnlineBatchGenerateResult groupedUser = onlineUser.generateBatch(new OnlineBatchGenerateRequest(
                "on-grp-user",
                Arrays.asList(
                        new OnlineRequestGroup("g0", emptyRow, Collections.<Map<String, List<?>>>emptyList()),
                        new OnlineRequestGroup("g1", missingRow, Collections.<Map<String, List<?>>>emptyList()))));
        assertEquals(Collections.<Object>singletonList("#"), groupedUser.groupResults().get(0).featureValues().get("out"));
        assertEquals(Collections.<Object>singletonList("OUT"), groupedUser.groupResults().get(1).featureValues().get("out"));
        assertEquals(Collections.<Object>singletonList("LOWER_OUT"), groupedUser.groupResults().get(0).featureValues().get("lowered"));
        assertEquals(Collections.<Object>singletonList("LOWER_OUT"), groupedUser.groupResults().get(1).featureValues().get("lowered"));
    }

    @Test
    public void defaultModeWithoutPropagateMissingInputsStillFillsRawDefaultForMissingKey() {
        FeatureDagEngine offline = FeatureDagEngine.init(
                MISSING_PROPAGATION_USER_CONFIG,
                InitOptions.builder()
                        .environment(ExecutionEnvironment.OFFLINE)
                        .propagateMissingInputs(false)
                        .build());
        Map<String, List<?>> emptyRow = Collections.<String, List<?>>singletonMap("s", Collections.<Object>singletonList(""));
        Map<String, List<?>> missingRow = Collections.<String, List<?>>emptyMap();
        OfflineBatchGenerateResult result = offline.generateBatch(
                new OfflineBatchGenerateRequest("legacy", Arrays.asList(emptyRow, missingRow)));
        assertEquals(Collections.<Object>singletonList("#"), result.rows().get(0).get("out"));
        assertEquals(Collections.<Object>singletonList("BASE#BASE"), result.rows().get(1).get("out"));
    }

    @Test
    public void rawFeatureAsDirectRootAppliesRawDefaultOnlyToMissingRow() {
        FeatureDefinition rawS = FeatureDefinition.builder()
                .name("s")
                .role(FeatureRole.RAW)
                .dataType(DataType.STRING)
                .addEntityScope(EntityScope.USER)
                .sourceBinding("s")
                .outputPolicy(OutputPolicy.OUTPUT)
                .declaredValueShape(ValueShape.SCALAR)
                .defaultValue("BASE")
                .build();
        OperatorRegistry operators = OperatorRegistry.standard();
        LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), operators)
                .build(Collections.singletonList(rawS), Collections.singleton("s"));
        PhysicalPlan plan = new PhysicalPlanner(operators).plan(
                new LogicalDagOptimizer(operators).analyze(dag), ExecutionEnvironment.OFFLINE, "raw-root");
        DagRuntime runtime = new DagRuntime(
                operators, PhysicalExecutorRegistry.standard(SequenceIndexRegistry.standard()), true);

        Map<String, Object> row0 = Collections.<String, Object>singletonMap("s", "");
        Map<String, Object> row1 = Collections.<String, Object>emptyMap();
        ExecutionResult execution = runtime.execute(
                plan, ExecutionContext.offlineBatch("b", Arrays.asList(row0, row1)));
        OfflineBatchValue value = (OfflineBatchValue) execution.feature("s");
        assertEquals(Arrays.<Object>asList("", "BASE"), value.values());
    }
}
