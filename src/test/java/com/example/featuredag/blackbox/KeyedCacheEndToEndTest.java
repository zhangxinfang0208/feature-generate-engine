package com.example.featuredag.blackbox;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.FusionExtension;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.blackbox.EndToEndCases.Group;
import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.KeyedSequenceFilterSemantic;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.SequenceCardinalitySemantic;
import com.example.featuredag.operator.SequenceKeyDomain;
import com.example.featuredag.operator.SequenceKeyDomains;
import com.example.featuredag.operator.builtin.AbstractBuiltinOperator;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.PhysicalExecutorIds;
import com.example.featuredag.physical.rewrite.CountAfterKeyedSequenceFilterRule;
import com.example.featuredag.physical.rewrite.PhysicalRewriteRule;
import com.example.featuredag.runtime.CacheKind;
import com.example.featuredag.runtime.PhysicalExecutor;
import com.example.featuredag.runtime.SequenceIndexRegistry;
import com.example.featuredag.runtime.SequenceKeyCountExecutor;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.util.Collections.singleton;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.junit.Assert.*;

/** 标准算子没有声明按键过滤和基数语义。通过公开扩展入口驱动仓库的索引计数执行器。 */
public class KeyedCacheEndToEndTest {
    private static final SequenceKeyDomain REGION = new SequenceKeyDomain("event.region");
    private static EndToEndCases cases;

    @BeforeClass
    public static void loadCases() throws IOException {
        cases = new EndToEndCases("keyed", Arrays.asList("left_key", "right_key"),
                Arrays.asList("left_count", "right_count", "subset_count", "region_count"));
    }

    private static final class Filter extends AbstractBuiltinOperator {
        private final String field;

        Filter(String name, String field, SequenceKeyDomain domain) {
            super(name, 2, 2, true, true, singletonList(new KeyedSequenceFilterSemantic(0, 1, domain)));
            this.field = field;
        }

        @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
            Set<EntityScope> scopes = new LinkedHashSet<>(inputs.get(0).entityScopes());
            scopes.addAll(inputs.get(1).entityScopes());
            return new OperatorInference(DataType.EVENT_SEQUENCE, scopes, ValueShape.SEQUENCE);
        }

        @Override public Object evaluate(List<Object> args) {
            OperatorSequence events = (OperatorSequence) args.get(0);
            if ("region".equals(field)) {
                for (int i = 0; i < events.size(); i++) {
                    region(((Map<?, ?>) events.elementAt(i)).get(field));
                }
            }
            return events.filterByColumn(field, args.get(1));
        }
    }

    private static Object region(Object key) {
        if (!(key instanceof String)) throw new IllegalArgumentException("Missing event region");
        return key;
    }

    private static final class Count extends AbstractBuiltinOperator {
        Count(boolean deterministic) {
            super("event_count", 1, 1, deterministic, true, singletonList(new SequenceCardinalitySemantic(0)));
        }

        @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
            return new OperatorInference(DataType.INT, inputs.get(0).entityScopes(), ValueShape.SCALAR);
        }

        @Override public Object evaluate(List<Object> args) {
            return ((OperatorSequence) args.get(0)).size();
        }
    }

    private static final class IndexFusion implements FusionExtension {
        @Override public String executorId() { return PhysicalExecutorIds.SEQUENCE_KEY_COUNT; }

        @Override public List<PhysicalRewriteRule> rules() {
            return singletonList(new CountAfterKeyedSequenceFilterRule());
        }

        @Override public PhysicalExecutor executor() {
            return new SequenceKeyCountExecutor(SequenceIndexRegistry.standard().register(REGION,
                    (block, i) -> block.columnValueAt("region", i), KeyedCacheEndToEndTest::region));
        }
    }

    private static FeatureDagEngine engine(ExecutionEnvironment env, boolean fusion, EndToEndTrace trace) {
        return engine(env, fusion, trace, new Count(true));
    }

    private static FeatureDagEngine engine(ExecutionEnvironment env, boolean fusion, EndToEndTrace trace, Count count) {
        return FeatureDagEngine.init(cases.model, InitOptions.builder().environment(env)
                .addOperatorExtension(new Filter("industry_filter", "industryId", SequenceKeyDomains.INDUSTRY))
                .addOperatorExtension(new Filter("region_filter", "region", REGION))
                .addOperatorExtension(count).addFusionExtension(new IndexFusion())
                .fusionEnabled(fusion).propagateMissingInputs(true).runtimeTraceObserver(trace).build());
    }

    @Test
    public void nonDeterministicDeclarationPreventsIndexedReuse() {
        EndToEndTrace trace = new EndToEndTrace();
        cases.verifyOnline(engine(ExecutionEnvironment.ONLINE, true, trace, new Count(false)));
        assertTrue(trace.batch.containsKey("event_count"));
        assertTrue(trace.rules.isEmpty());
        trace.assertNoCache();
    }

    @Test
    public void everyObservableCacheKindHasARealHit() throws IOException {
        EndToEndTrace trace = new EndToEndTrace();
        EndToEndCases standard = EndToEndCases.fusion();
        standard.verifyOnline(FeatureDagEngine.init(standard.model, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).fusionEnabled(true)
                .propagateMissingInputs(true).runtimeTraceObserver(trace).build()));
        cases.verifyOnline(engine(ExecutionEnvironment.ONLINE, true, trace));
        // 独立位置表与融合缓存是两条路径，使用真实切片触发未融合的 min。
        String model = "{\"feature_set_name\":\"positions\",\"version\":\"1\",\"features\":["
                + "{\"definition_type\":\"BASE\",\"name\":\"xs\",\"entity_scopes\":[\"USER\"],"
                + "\"type\":\"INT\",\"value_shape\":\"SEQUENCE\"},"
                + "{\"definition_type\":\"BASE\",\"name\":\"idx\",\"entity_scopes\":[\"ITEM\"],"
                + "\"type\":\"INT\",\"value_shape\":\"SEQUENCE\"},"
                + "{\"definition_type\":\"DERIVED\",\"name\":\"limited\",\"type\":\"INT\","
                + "\"value_shape\":\"SEQUENCE\",\"expression\":\"min(slice_by_indices(xs,idx),5)\"}]}";
        FeatureDagEngine standalone = FeatureDagEngine.init(model, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).fusionEnabled(false)
                .standalonePositionReuseEnabled(true).runtimeTraceObserver(trace).build());
        Map<String, List<?>> row = singletonMap("idx", Arrays.asList(1, 0));
        GenerateResult limited = standalone.generate(new OnlineGenerateRequest("positions",
                singletonMap("xs", Arrays.asList(1, 8)), Arrays.asList(row, row)));
        assertEquals(Arrays.asList(5, 1), limited.candidateFeatureValues().get(1).get("limited"));
        trace.assertCache(CacheKind.STANDALONE_POSITION, 2, 2, 1);
        trace.assertWork(CacheKind.STANDALONE_POSITION, 4, 2);
        EndToEndTrace.assertCoverage("cache hits", EnumSet.allOf(CacheKind.class), trace.cacheHits);
    }

    @Test
    public void sharedIndexAndCountsRespectViewDomainGroupAndRequestBoundaries() {
        cases.verifyOffline(engine(ExecutionEnvironment.OFFLINE, false, new EndToEndTrace()));
        EndToEndTrace plain = new EndToEndTrace();
        FeatureDagEngine baseline = engine(ExecutionEnvironment.ONLINE, false, plain);
        cases.verifyOnline(baseline);
        cases.verifyColumnar(baseline);
        assertTrue(plain.rules.isEmpty());

        EndToEndTrace trace = new EndToEndTrace();
        FeatureDagEngine indexed = engine(ExecutionEnvironment.ONLINE, true, trace);
        cases.verifyColumnar(indexed);
        for (Group group : cases.groups) {
            GenerateResult result = indexed.generate(new OnlineGenerateRequest("same-id", group.shared, group.rows()));
            assertEquals("same-id", result.executionId());
            EndToEndCases.assertContents("same-id", group, result);
            assertEquals(singleton(CountAfterKeyedSequenceFilterRule.RULE_ID), trace.rules);
            // 4 个计数节点共用原序列行业索引，过滤视图与地域各建一个索引。
            trace.assertCache(CacheKind.SEQUENCE_INDEX, 1, 3, 3);
            // 每节点 3 个候选去重为 2 个键，左右查询仅 A 重叠。
            trace.assertCache(CacheKind.SEQUENCE_COUNT, 1, 7, 7);
            trace.assertWork(CacheKind.SEQUENCE_COUNT, 12, 8);
        }
        cases.verifyOnline(indexed);
        trace.assertCache(CacheKind.SEQUENCE_INDEX, 2, 6, 6);
        trace.assertCache(CacheKind.SEQUENCE_COUNT, 2, 14, 14);
        trace.assertWork(CacheKind.SEQUENCE_COUNT, 24, 16);
    }

    @Test
    public void failedIndexBuildDoesNotWriteCacheOrAffectIndustryCounts() {
        Group group = cases.groups[0];
        Map<String, List<?>> broken = singletonMap("events", Arrays.asList(
                singletonMap("industryId", "A"), singletonMap("industryId", "B"), singletonMap("industryId", "A")));
        for (boolean enabled : new boolean[] {false, true}) {
            EndToEndTrace trace = new EndToEndTrace();
            FeatureDagEngine engine = engine(ExecutionEnvironment.ONLINE, enabled, trace);
            GenerateResult result = engine.generate(new OnlineGenerateRequest(group.id, broken, group.rows()));
            assertEquals(group.items.size(), result.candidateFeatureValues().size());
            for (int i = 0; i < group.items.size(); i++) {
                Map<String, List<?>> expected = new LinkedHashMap<>(group.items.get(i).expected);
                expected.put("region_count", singletonList(-1));
                ExternalGoldenCasesVerifier.assertValues("broken/" + i, expected, result.candidateFeatureValues().get(i));
            }
            if (enabled) {
                trace.assertCache(CacheKind.SEQUENCE_INDEX, 1, 3, 2);
                trace.assertCache(CacheKind.SEQUENCE_COUNT, 1, 5, 5);
            }
            EndToEndCases.assertRows("retry", group,
                    engine.generate(new OnlineGenerateRequest(group.id, group.shared, group.rows())));
        }
    }
}
