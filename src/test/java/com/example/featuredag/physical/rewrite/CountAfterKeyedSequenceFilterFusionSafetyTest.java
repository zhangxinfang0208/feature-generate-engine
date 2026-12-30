package com.example.featuredag.physical.rewrite;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.FeatureGenerationException;
import com.example.featuredag.api.FusionExtension;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineBatchGenerateRequest;
import com.example.featuredag.api.OnlineColumnarGenerateRequest;
import com.example.featuredag.api.OnlineColumnarGenerateResult;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.api.OnlineRequestGroup;
import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.definition.FeatureRole;
import com.example.featuredag.definition.OutputPolicy;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.operator.KeyedSequenceFilterSemantic;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.OperatorSemantic;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.SequenceCardinalitySemantic;
import com.example.featuredag.operator.SequenceKeyDomain;
import com.example.featuredag.operator.SequenceKeyDomains;
import com.example.featuredag.operator.builtin.AbstractBuiltinOperator;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.PhysicalExecutorIds;
import com.example.featuredag.physical.PhysicalPlan;
import com.example.featuredag.physical.PhysicalPlanner;
import com.example.featuredag.planning.LogicalDagOptimizer;
import com.example.featuredag.runtime.CandidateBatchValue;
import com.example.featuredag.runtime.DagRuntime;
import com.example.featuredag.runtime.ExecutionContext;
import com.example.featuredag.runtime.ExecutionResult;
import com.example.featuredag.runtime.FeatureEvaluationException;
import com.example.featuredag.runtime.PhysicalExecutor;
import com.example.featuredag.runtime.PhysicalExecutorRegistry;
import com.example.featuredag.runtime.SequenceBlock;
import com.example.featuredag.runtime.SequenceIndexRegistry;
import com.example.featuredag.runtime.SequenceKeyCountExecutor;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 参考 KeyedCacheEndToEndTest，通过真实 FeatureDagEngine 与物理计划验证
 * CountAfterKeyedSequenceFilterRule 的合法直接融合、分组失败隔离、融合开关等价与保守回退。
 */
public class CountAfterKeyedSequenceFilterFusionSafetyTest {
    private static final SequenceKeyDomain REGION = new SequenceKeyDomain("event.region");

    private static final class EventFilter extends AbstractBuiltinOperator {
        private final String field;

        EventFilter(String name, String field, SequenceKeyDomain domain, int maxArgs) {
            super(name, 2, maxArgs, true, true,
                    Collections.<OperatorSemantic>singletonList(
                            new KeyedSequenceFilterSemantic(0, 1, domain)));
            this.field = field;
        }

        @Override
        public OperatorInference infer(List<OperatorInputMetadata> inputs) {
            Set<EntityScope> scopes = new LinkedHashSet<EntityScope>();
            for (OperatorInputMetadata input : inputs) scopes.addAll(input.entityScopes());
            return new OperatorInference(inputs.get(0).outputType(), scopes, ValueShape.SEQUENCE);
        }

        @Override
        public Object evaluate(List<Object> args) {
            if (args.size() == 3 && "skip".equals(args.get(2))) {
                return Collections.emptyList();
            }
            Object raw = args.get(0);
            if (raw instanceof OperatorSequence) {
                OperatorSequence events = (OperatorSequence) raw;
                if ("region".equals(field)) {
                    for (int i = 0; i < events.size(); i++) {
                        requireRegion(((Map<?, ?>) events.elementAt(i)).get(field));
                    }
                }
                return events.filterByColumn(field, args.get(1));
            }
            if (raw instanceof List<?> && "string_filter".equals(name())) {
                List<Object> matched = new ArrayList<Object>();
                Object target = args.get(1);
                for (Object item : (List<?>) raw) {
                    if (target == null ? item == null : target.equals(item)) matched.add(item);
                }
                return Collections.unmodifiableList(matched);
            }
            throw new IllegalArgumentException(name() + " requires OperatorSequence, got: " + raw);
        }
    }

    private static final class EventCount extends AbstractBuiltinOperator {
        EventCount(String name, int maxArgs) {
            super(name, 1, maxArgs, true, true,
                    Collections.<OperatorSemantic>singletonList(new SequenceCardinalitySemantic(0)));
        }

        @Override
        public OperatorInference infer(List<OperatorInputMetadata> inputs) {
            Set<EntityScope> scopes = new LinkedHashSet<EntityScope>();
            for (OperatorInputMetadata input : inputs) scopes.addAll(input.entityScopes());
            return new OperatorInference(DataType.INT, scopes, ValueShape.SCALAR);
        }

        @Override
        public Object evaluate(List<Object> args) {
            Object raw = args.get(0);
            int size;
            if (raw instanceof OperatorSequence) {
                size = ((OperatorSequence) raw).size();
            } else if (raw instanceof List<?>) {
                size = ((List<?>) raw).size();
            } else {
                throw new IllegalArgumentException(name() + " expects sequence");
            }
            if (args.size() == 2) {
                return Integer.valueOf(size + ((Number) args.get(1)).intValue());
            }
            return Integer.valueOf(size);
        }
    }

    private static final class KeyedIndexFusion implements FusionExtension {
        @Override public String executorId() { return PhysicalExecutorIds.SEQUENCE_KEY_COUNT; }

        @Override
        public List<PhysicalRewriteRule> rules() {
            return Collections.<PhysicalRewriteRule>singletonList(new CountAfterKeyedSequenceFilterRule());
        }

        @Override
        public PhysicalExecutor executor() {
            SequenceIndexRegistry registry = SequenceIndexRegistry.standard().register(
                    REGION,
                    (block, index) -> block.columnValueAt("region", index),
                    CountAfterKeyedSequenceFilterFusionSafetyTest::requireRegion);
            return new SequenceKeyCountExecutor(registry);
        }
    }

    private static Object requireRegion(Object value) {
        if (!(value instanceof String)) throw new IllegalArgumentException("Missing event region");
        return value;
    }

    private static FeatureDagEngine initEngine(String config, boolean fusion, boolean propagateMissing) {
        return FeatureDagEngine.init(config, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE)
                .addOperatorExtension(new EventFilter("industry_filter", "industryId", SequenceKeyDomains.INDUSTRY, 3))
                .addOperatorExtension(new EventFilter("region_filter", "region", REGION, 2))
                .addOperatorExtension(new EventFilter("string_filter", "industryId", SequenceKeyDomains.INDUSTRY, 2))
                .addOperatorExtension(new EventCount("event_count", 2))
                .addFusionExtension(new KeyedIndexFusion())
                .fusionEnabled(fusion)
                .propagateMissingInputs(propagateMissing)
                .build());
    }

    @Test
    public void directEventSequenceFusionMatchesUnfusedAndIsolatesGroupFailures() {
        String config =
                "{\"feature_set_name\":\"direct_keyed\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"events\",\"definition_type\":\"BASE\",\"type\":\"EVENT_SEQUENCE\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"k\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},"
                + "{\"name\":\"ind_cnt\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"dft\":-1,"
                + "\"expression\":\"event_count(industry_filter(events,k))\"},"
                + "{\"name\":\"sub_cnt\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"dft\":-1,"
                + "\"expression\":\"event_count(industry_filter(industry_filter(events,'A'),k))\"},"
                + "{\"name\":\"reg_cnt\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"dft\":-1,"
                + "\"expression\":\"event_count(region_filter(events,k))\"}"
                + "]}";
        FeatureDagEngine plain = initEngine(config, false, true);
        FeatureDagEngine fused = initEngine(config, true, true);
        assertFalse(plain.describePhysicalPlan().contains("SPECIALIZED/sequence-key-count"));
        assertTrue(fused.describePhysicalPlan().contains("SPECIALIZED/sequence-key-count"));
        assertTrue(fused.describePhysicalPlan().contains(
                "rewriteRuleId=" + CountAfterKeyedSequenceFilterRule.RULE_ID));

        List<Map<String, Object>> brokenEvents = Arrays.asList(
                event("A", null), event("B", "R1"));
        List<Map<String, Object>> validEvents = Arrays.asList(
                event("A", "R1"), event("A", "R2"), event("B", "R1"));
        List<Map<String, List<?>>> candidates = Arrays.asList(
                Collections.<String, List<?>>singletonMap("k", Collections.singletonList("A")),
                Collections.<String, List<?>>singletonMap("k", Collections.singletonList("R1")));

        // 多分组批：组 0 缺 region 导致 region_count 回退，组 1 与组 0 的 industry 计数均正常。
        OnlineBatchGenerateRequest batch = new OnlineBatchGenerateRequest("grp", Arrays.asList(
                new OnlineRequestGroup("broken",
                        Collections.<String, List<?>>singletonMap("events", brokenEvents), candidates),
                new OnlineRequestGroup("valid",
                        Collections.<String, List<?>>singletonMap("events", validEvents), candidates)));
        List<GenerateResult> plainGroups = plain.generateBatch(batch).groupResults();
        List<GenerateResult> fusedGroups = fused.generateBatch(batch).groupResults();
        assertEquals(2, fusedGroups.size());
        for (int g = 0; g < 2; g++) {
            assertEquals(plainGroups.get(g).featureValues(), fusedGroups.get(g).featureValues());
            assertEquals(plainGroups.get(g).candidateFeatureValues(), fusedGroups.get(g).candidateFeatureValues());
        }
        assertEquals(Collections.singletonList(1), fusedGroups.get(0).candidateFeatureValues().get(0).get("ind_cnt"));
        assertEquals(Collections.singletonList(-1), fusedGroups.get(0).candidateFeatureValues().get(0).get("reg_cnt"));
        assertEquals(Collections.singletonList(2), fusedGroups.get(1).candidateFeatureValues().get(0).get("sub_cnt"));
        assertEquals(Collections.singletonList(2), fusedGroups.get(1).candidateFeatureValues().get(1).get("reg_cnt"));

        // 单请求与列式入口同样与未融合路径等价。
        OnlineColumnarGenerateRequest colReq = new OnlineColumnarGenerateRequest(
                "col",
                Collections.<String, List<?>>singletonMap("events", validEvents),
                Arrays.asList("c0", "c1"),
                Collections.<String, List<?>>singletonMap("k", Arrays.asList("A", "R1")));
        OnlineColumnarGenerateResult plainCol = plain.generateColumnarResult(colReq);
        OnlineColumnarGenerateResult fusedCol = fused.generateColumnarResult(colReq);
        assertEquals(plainCol.sharedFeatureValues(), fusedCol.sharedFeatureValues());
        assertEquals(plainCol.candidateFeatureColumns(), fusedCol.candidateFeatureColumns());
    }

    @Test
    public void extraArgumentsAndNonEventSequencesFallbackToGenericPlanWithSwitchEquivalence() {
        String config =
                "{\"feature_set_name\":\"fallback_cases\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"events\",\"definition_type\":\"BASE\",\"type\":\"EVENT_SEQUENCE\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"tags\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"k\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},"
                + "{\"name\":\"skip_cnt\",\"definition_type\":\"DERIVED\",\"type\":\"INT\","
                + "\"expression\":\"event_count(industry_filter(events,k,'skip'))\"},"
                + "{\"name\":\"offset_cnt\",\"definition_type\":\"DERIVED\",\"type\":\"INT\","
                + "\"expression\":\"event_count(industry_filter(events,k),10)\"},"
                + "{\"name\":\"str_cnt\",\"definition_type\":\"DERIVED\",\"type\":\"INT\","
                + "\"expression\":\"event_count(string_filter(tags,k))\"},"
                + "{\"name\":\"sliced_cnt\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"dft\":-1,"
                + "\"expression\":\"event_count(industry_filter(slice_by_indices(events,[0]),k))\"}"
                + "]}";
        FeatureDagEngine plain = initEngine(config, false, true);
        FeatureDagEngine fused = initEngine(config, true, true);
        assertFalse(
                "所有超参数/非事件/非 SequenceValue 场景都必须回退到通用计划",
                fused.describePhysicalPlan().contains("SPECIALIZED/sequence-key-count"));

        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        shared.put("events", Arrays.asList(event("A", "R1"), event("B", "R1")));
        shared.put("tags", Arrays.asList("A", "A", "B"));
        OnlineColumnarGenerateRequest request = new OnlineColumnarGenerateRequest(
                "fb", shared, Arrays.asList("c0", "c1"),
                Collections.<String, List<?>>singletonMap("k", Arrays.asList("A", "B")));

        OnlineColumnarGenerateResult plainResult = plain.generateColumnarResult(request);
        OnlineColumnarGenerateResult fusedResult = fused.generateColumnarResult(request);
        assertEquals(plainResult.candidateFeatureColumns(), fusedResult.candidateFeatureColumns());
        assertEquals(Arrays.asList(0, 0), fusedResult.candidateFeatureColumns().get("skip_cnt"));
        assertEquals(Arrays.asList(11, 11), fusedResult.candidateFeatureColumns().get("offset_cnt"));
        assertEquals(Arrays.asList(2, 1), fusedResult.candidateFeatureColumns().get("str_cnt"));
        assertEquals(Arrays.asList(-1, -1), fusedResult.candidateFeatureColumns().get("sliced_cnt"));
    }

    @Test
    public void intermediateFeatureOutputFailureBoundaryIsNeverSwallowed() {
        String config =
                "{\"feature_set_name\":\"mid_boundary\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"events\",\"definition_type\":\"BASE\",\"type\":\"EVENT_SEQUENCE\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"k\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},"
                + "{\"name\":\"filtered\",\"definition_type\":\"DERIVED\",\"type\":\"EVENT_SEQUENCE\",\"value_shape\":\"SEQUENCE\","
                + "\"output_policy\":\"INTERNAL_ONLY\",\"expression\":\"region_filter(events,k)\"},"
                + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"dft\":-1,"
                + "\"expression\":\"event_count(filtered)\"}"
                + "]}";
        FeatureDagEngine plain = initEngine(config, false, true);
        FeatureDagEngine fused = initEngine(config, true, true);
        assertFalse(
                "中间 FeatureOutputNode 不得被融合吞掉",
                fused.describePhysicalPlan().contains("SPECIALIZED/sequence-key-count"));

        List<Map<String, List<?>>> candidates = Collections.singletonList(
                Collections.<String, List<?>>singletonMap("k", Collections.singletonList("R1")));
        Map<String, List<?>> brokenShared = Collections.<String, List<?>>singletonMap(
                "events", Collections.singletonList(event("A", null)));
        // 即使 out 配置了 dft=-1，中间特征 filtered 无 dft，开/关融合都必须在 filtered 边界失败。
        for (FeatureDagEngine engine : Arrays.asList(plain, fused)) {
            try {
                engine.generate(new OnlineGenerateRequest("fail-mid", brokenShared, candidates));
                fail("Expected failure at intermediate FeatureOutput boundary 'filtered'");
            } catch (FeatureGenerationException error) {
                FeatureEvaluationException boundary = findCause(error, FeatureEvaluationException.class);
                assertEquals("filtered", boundary.featureName());
            }
        }

        // 合法输入下开/关融合结果一致。
        Map<String, List<?>> validShared = Collections.<String, List<?>>singletonMap(
                "events", Arrays.asList(event("A", "R1"), event("B", "R1")));
        GenerateResult plainOk = plain.generate(new OnlineGenerateRequest("ok", validShared, candidates));
        GenerateResult fusedOk = fused.generate(new OnlineGenerateRequest("ok", validShared, candidates));
        assertEquals(plainOk.candidateFeatureValues(), fusedOk.candidateFeatureValues());
        assertEquals(Collections.singletonList(2), fusedOk.candidateFeatureValues().get(0).get("out"));
    }

    @Test
    public void illegalListDefaultOnDerivedAndSourceEventSequenceFallsBackAndIsolatesGroups() {
        // 场景 A：JSON 中 UNKNOWN 派生事件序列带非法列表默认值 dft=[]，空过滤后落为 List。
        String derivedListDftConfig =
                "{\"feature_set_name\":\"illegal_list_dft\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"events\",\"definition_type\":\"BASE\",\"type\":\"EVENT_SEQUENCE\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"k\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},"
                + "{\"name\":\"sub\",\"definition_type\":\"DERIVED\",\"type\":\"UNKNOWN\",\"output_policy\":\"INTERNAL_ONLY\","
                + "\"dft\":[],\"expression\":\"industry_filter(events,'A')\"},"
                + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"dft\":-1,"
                + "\"expression\":\"event_count(industry_filter(sub,k))\"}"
                + "]}";
        FeatureDagEngine plain = initEngine(derivedListDftConfig, false, false);
        FeatureDagEngine fused = initEngine(derivedListDftConfig, true, false);
        assertFalse(
                "带非法列表默认值的派生事件序列不得命中融合",
                fused.describePhysicalPlan().contains("SPECIALIZED/sequence-key-count"));

        List<Map<String, List<?>>> candidates = Arrays.asList(
                Collections.<String, List<?>>singletonMap("k", Collections.singletonList("A")),
                Collections.<String, List<?>>singletonMap("k", Collections.singletonList("B")));
        OnlineBatchGenerateRequest batch = new OnlineBatchGenerateRequest("list-dft-batch", Arrays.asList(
                new OnlineRequestGroup("empty-sub",
                        Collections.<String, List<?>>singletonMap("events", Collections.singletonList(event("B", "R1"))),
                        candidates),
                new OnlineRequestGroup("valid-sub",
                        Collections.<String, List<?>>singletonMap("events", Arrays.asList(event("A", "R1"), event("A", "R2"))),
                        candidates)));
        List<GenerateResult> plainGroups = plain.generateBatch(batch).groupResults();
        List<GenerateResult> fusedGroups = fused.generateBatch(batch).groupResults();
        assertEquals(plainGroups.get(0).candidateFeatureValues(), fusedGroups.get(0).candidateFeatureValues());
        assertEquals(plainGroups.get(1).candidateFeatureValues(), fusedGroups.get(1).candidateFeatureValues());
        // 组 0 的 sub 命中非法列表默认值 []，仅组 0 回退为 -1，组 1 正常计数 [2, 0]。
        assertEquals(Collections.singletonList(-1), fusedGroups.get(0).candidateFeatureValues().get(0).get("out"));
        assertEquals(Collections.singletonList(-1), fusedGroups.get(0).candidateFeatureValues().get(1).get("out"));
        assertEquals(Collections.singletonList(2), fusedGroups.get(1).candidateFeatureValues().get(0).get("out"));
        assertEquals(Collections.singletonList(0), fusedGroups.get(1).candidateFeatureValues().get(1).get("out"));

        // 场景 B：编程式 FeatureDefinition 为 RAW EVENT_SEQUENCE 设置非法列表默认值 []。
        OperatorRegistry operators = new OperatorRegistry()
                .register(new EventFilter("industry_filter", "industryId", SequenceKeyDomains.INDUSTRY, 2))
                .register(new EventCount("event_count", 1));
        List<FeatureDefinition> definitions = Arrays.asList(
                FeatureDefinition.builder()
                        .name("events")
                        .role(FeatureRole.RAW)
                        .dataType(DataType.EVENT_SEQUENCE)
                        .addEntityScope(EntityScope.USER)
                        .sourceBinding("events")
                        .declaredValueShape(ValueShape.SEQUENCE)
                        .defaultValue(Collections.emptyList())
                        .build(),
                FeatureDefinition.raw("k", DataType.STRING, EntityScope.ITEM, null),
                FeatureDefinition.builder()
                        .name("out")
                        .role(FeatureRole.DERIVED)
                        .dataType(DataType.INT)
                        .expressionContent("event_count(industry_filter(events, k))")
                        .defaultValue(Integer.valueOf(-1))
                        .outputPolicy(OutputPolicy.OUTPUT)
                        .build());
        LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), operators)
                .build(definitions, Collections.singleton("out"));
        PhysicalRewriteRegistry rewrites = new PhysicalRewriteRegistry()
                .register(new CountAfterKeyedSequenceFilterRule());
        PhysicalPlan plan = new PhysicalPlanner(operators, rewrites).plan(
                new LogicalDagOptimizer(operators).analyze(dag), ExecutionEnvironment.ONLINE, "source-list-dft");
        assertTrue(
                "带非法列表默认值的源事件序列不应产出 SPECIALIZED 融合节点",
                plan.nodes().stream().noneMatch(n -> PhysicalExecutorIds.SEQUENCE_KEY_COUNT.equals(n.executorId())));

        DagRuntime runtime = new DagRuntime(
                operators, PhysicalExecutorRegistry.standard(SequenceIndexRegistry.standard()), false);
        SequenceBlock validBlock = new SequenceBlock("valid-seq", 1L,
                Arrays.asList(event("A", "R1"), event("A", "R2")));
        ExecutionContext batchContext = ExecutionContext.onlineBatch(
                "prog-batch",
                Arrays.asList("missing-group", "valid-group"),
                Arrays.asList(
                        Collections.<String, Object>emptyMap(),
                        Collections.<String, Object>singletonMap("events", validBlock)),
                Arrays.asList(
                        Collections.singletonList(Collections.<String, Object>singletonMap("k", "A")),
                        Arrays.asList(
                                Collections.<String, Object>singletonMap("k", "A"),
                                Collections.<String, Object>singletonMap("k", "B"))));
        ExecutionResult execResult = runtime.execute(plan, batchContext);
        CandidateBatchValue outValues = (CandidateBatchValue) execResult.feature("out");
        assertEquals(Arrays.<Object>asList(Integer.valueOf(-1), Integer.valueOf(2), Integer.valueOf(0)),
                outValues.values());
    }

    private static Map<String, Object> event(String industryId, String region) {
        Map<String, Object> row = new LinkedHashMap<String, Object>();
        row.put("industryId", industryId);
        if (region != null) row.put("region", region);
        return row;
    }

    private static <T extends Throwable> T findCause(Throwable error, Class<T> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) return type.cast(current);
            current = current.getCause();
        }
        fail("Expected cause of type " + type.getName() + " in " + error);
        return null;
    }
}
