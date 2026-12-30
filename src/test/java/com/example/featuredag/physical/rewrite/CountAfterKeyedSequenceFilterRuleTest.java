package com.example.featuredag.physical.rewrite;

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
import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.OperatorSemantic;
import com.example.featuredag.operator.SequenceCardinalitySemantic;
import com.example.featuredag.operator.SequenceKeyDomains;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.LogicalDagOptimizer;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 覆盖 CountAfterKeyedSequenceFilterRule 对输入实体域、事件序列类型、精确参数个数、
 * 中间 FeatureOutput 边界与非法默认值的保守校验。
 */
public class CountAfterKeyedSequenceFilterRuleTest {

    @Test
    public void refusesToFuseWhenSequenceInputIsItemScoped() {
        // 序列和 key 都随 ITEM 变化：运行时序列输入会是候选向量而非 SequenceValue。
        Optional<PhysicalRewrite> match = matchRewrite(EntityScope.ITEM, DataType.EVENT_SEQUENCE);
        assertFalse("ITEM 域序列必须回退到未融合执行", match.isPresent());
    }

    @Test
    public void fusesWhenSequenceInputIsRequestScoped() {
        // 请求级共享 EVENT_SEQUENCE、key 随 ITEM 变化：专用执行器的合法直接融合场景。
        Optional<PhysicalRewrite> match = matchRewrite(EntityScope.USER, DataType.EVENT_SEQUENCE);
        assertTrue("请求级共享 EVENT_SEQUENCE 应当可以融合", match.isPresent());
    }

    @Test
    public void refusesToFuseWhenSequenceInputIsNotEventSequence() {
        // 普通 STRING 序列在运行时是 ListSequenceValue 而非 SequenceValue，必须回退。
        Optional<PhysicalRewrite> match = matchRewrite(EntityScope.USER, DataType.STRING);
        assertFalse("非 EVENT_SEQUENCE 输入不得命中 sequence-key-count 融合", match.isPresent());
    }

    @Test
    public void refusesToFuseAcrossDerivedFeatureDefaultBoundary() {
        assertFalse(
                "融合不得跳过带 dft 的衍生特征边界",
                matchAcrossIntermediateFeature(Collections.singletonMap("fallback", Boolean.TRUE)).isPresent());
    }

    @Test
    public void refusesToFuseAcrossIntermediateFeatureOutputWithoutDefault() {
        assertFalse(
                "融合不得吞掉无 dft 的中间 FeatureOutput 失败边界",
                matchAcrossIntermediateFeature(null).isPresent());
    }

    @Test
    public void refusesToFuseWhenFilterOrAggregateHasExtraArguments() {
        OperatorRegistry registry = new OperatorRegistry()
                .register(new FlexibleKeyedFilterOperator())
                .register(new FlexibleCardinalityOperator());
        List<FeatureDefinition> definitions = Arrays.asList(
                eventSequence("seq", EntityScope.USER, null),
                FeatureDefinition.raw("cand_key", DataType.STRING, EntityScope.ITEM, null),
                FeatureDefinition.raw("extra_flag", DataType.INT, EntityScope.USER, null),
                FeatureDefinition.derived(
                        "extra_agg_arg",
                        DataType.INT,
                        "flexagg(flexfilter(seq, cand_key), extra_flag)",
                        OutputPolicy.OUTPUT),
                FeatureDefinition.derived(
                        "filter_extra_only",
                        DataType.INT,
                        "flexagg(flexfilter(seq, cand_key, extra_flag))",
                        OutputPolicy.OUTPUT));

        LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), registry)
                .build(definitions, new LinkedHashSet<String>(Arrays.asList("extra_agg_arg", "filter_extra_only")));
        OptimizedLogicalPlan optimized = new LogicalDagOptimizer(registry).analyze(dag);
        CountAfterKeyedSequenceFilterRule rule = new CountAfterKeyedSequenceFilterRule();

        assertFalse("带额外参数的聚合不得融合", rule.match(
                optimized, dag.featureOutput("extra_agg_arg").producerNodeId(),
                ExecutionEnvironment.ONLINE, registry).isPresent());
        assertFalse("带额外参数的过滤不得融合", rule.match(
                optimized, dag.featureOutput("filter_extra_only").producerNodeId(),
                ExecutionEnvironment.ONLINE, registry).isPresent());
    }

    @Test
    public void refusesToFuseWhenEventSequenceSourceHasIllegalListDefault() {
        OperatorRegistry registry = new OperatorRegistry()
                .register(new FakeKeyedFilterOperator())
                .register(new FakeCardinalityOperator());
        List<FeatureDefinition> definitions = Arrays.asList(
                eventSequence("seq", EntityScope.USER, Collections.emptyList()),
                FeatureDefinition.raw("cand_key", DataType.STRING, EntityScope.ITEM, null),
                FeatureDefinition.derived(
                        "result", DataType.INT, "myagg(myfilter(seq, cand_key))", OutputPolicy.OUTPUT));

        LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), registry)
                .build(definitions, Collections.singleton("result"));
        OptimizedLogicalPlan optimized = new LogicalDagOptimizer(registry).analyze(dag);
        String aggregateNodeId = dag.featureOutput("result").producerNodeId();

        Optional<PhysicalRewrite> match = new CountAfterKeyedSequenceFilterRule()
                .match(optimized, aggregateNodeId, ExecutionEnvironment.ONLINE, registry);
        assertFalse("带非法列表默认值的 EVENT_SEQUENCE 源不得融合", match.isPresent());
    }

    @Test
    public void registryKeepsRewriteAfterExecutorGainsFailureRecovery() {
        Map<String, PhysicalRewrite> failFastRewrites = selectRewrites(false);
        assertTrue("无 dft 路径仍可使用既有融合", !failFastRewrites.isEmpty());
        assertTrue(failFastRewrites.values().iterator().next().failureRecoverySupported());

        Map<String, PhysicalRewrite> recoveredRewrites = selectRewrites(true);
        assertTrue("带 dft 的路径可使用已支持失败恢复的融合", !recoveredRewrites.isEmpty());
    }

    private static Optional<PhysicalRewrite> matchAcrossIntermediateFeature(Object defaultValue) {
        OperatorRegistry registry = new OperatorRegistry()
                .register(new FakeKeyedFilterOperator())
                .register(new FakeCardinalityOperator());
        FeatureDefinition.Builder filtered = FeatureDefinition.builder()
                .name("filtered")
                .role(FeatureRole.DERIVED)
                .dataType(DataType.EVENT_SEQUENCE)
                .expressionContent("myfilter(seq, cand_key)")
                .declaredValueShape(ValueShape.SEQUENCE)
                .outputPolicy(OutputPolicy.INTERNAL_ONLY);
        if (defaultValue != null) filtered.defaultValue(defaultValue);

        List<FeatureDefinition> definitions = Arrays.asList(
                eventSequence("seq", EntityScope.USER, null),
                FeatureDefinition.raw("cand_key", DataType.STRING, EntityScope.ITEM, null),
                filtered.build(),
                FeatureDefinition.derived(
                        "result", DataType.INT, "myagg(filtered)", OutputPolicy.OUTPUT));

        LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), registry)
                .build(definitions, Collections.singleton("result"));
        OptimizedLogicalPlan optimized = new LogicalDagOptimizer(registry).analyze(dag);
        String aggregateNodeId = dag.featureOutput("result").producerNodeId();

        return new CountAfterKeyedSequenceFilterRule()
                .match(optimized, aggregateNodeId, ExecutionEnvironment.ONLINE, registry);
    }

    private static Optional<PhysicalRewrite> matchRewrite(EntityScope sequenceScope, DataType sequenceType) {
        OperatorRegistry registry = new OperatorRegistry()
                .register(new FakeKeyedFilterOperator())
                .register(new FakeCardinalityOperator());

        List<FeatureDefinition> definitions = Arrays.asList(
                FeatureDefinition.builder()
                        .name("seq")
                        .role(FeatureRole.RAW)
                        .dataType(sequenceType)
                        .addEntityScope(sequenceScope)
                        .sourceBinding("seq")
                        .declaredValueShape(ValueShape.SEQUENCE)
                        .build(),
                FeatureDefinition.raw("cand_key", DataType.STRING, EntityScope.ITEM, null),
                FeatureDefinition.derived(
                        "result", DataType.INT, "myagg(myfilter(seq, cand_key))", OutputPolicy.OUTPUT));

        LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), registry)
                .build(definitions, Collections.singleton("result"));
        OptimizedLogicalPlan optimized = new LogicalDagOptimizer(registry).analyze(dag);
        String aggregateNodeId = dag.featureOutput("result").producerNodeId();

        return new CountAfterKeyedSequenceFilterRule()
                .match(optimized, aggregateNodeId, ExecutionEnvironment.ONLINE, registry);
    }

    private static Map<String, PhysicalRewrite> selectRewrites(boolean withDefault) {
        OperatorRegistry registry = new OperatorRegistry()
                .register(new FakeKeyedFilterOperator())
                .register(new FakeCardinalityOperator());
        FeatureDefinition.Builder result = FeatureDefinition.builder()
                .name("result")
                .role(FeatureRole.DERIVED)
                .dataType(DataType.INT)
                .expressionContent("myagg(myfilter(seq, cand_key))")
                .outputPolicy(OutputPolicy.OUTPUT);
        if (withDefault) result.defaultValue(Integer.valueOf(-1));
        List<FeatureDefinition> definitions = Arrays.asList(
                eventSequence("seq", EntityScope.USER, null),
                FeatureDefinition.raw("cand_key", DataType.STRING, EntityScope.ITEM, null),
                result.build());
        LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), registry)
                .build(definitions, Collections.singleton("result"));
        OptimizedLogicalPlan optimized = new LogicalDagOptimizer(registry).analyze(dag);

        return new PhysicalRewriteRegistry()
                .register(new CountAfterKeyedSequenceFilterRule())
                .select(optimized, ExecutionEnvironment.ONLINE, registry);
    }

    private static FeatureDefinition eventSequence(String name, EntityScope scope, Object defaultValue) {
        FeatureDefinition.Builder builder = FeatureDefinition.builder()
                .name(name)
                .role(FeatureRole.RAW)
                .dataType(DataType.EVENT_SEQUENCE)
                .addEntityScope(scope)
                .sourceBinding(name)
                .declaredValueShape(ValueShape.SEQUENCE);
        if (defaultValue != null) builder.defaultValue(defaultValue);
        return builder.build();
    }

    private static final class FakeKeyedFilterOperator implements OperatorDefinition {
        @Override public String name() { return "myfilter"; }
        @Override public int minArguments() { return 2; }
        @Override public int maxArguments() { return 2; }
        @Override public boolean deterministic() { return true; }
        @Override public boolean supportsSequenceView() { return false; }
        @Override public boolean sideEffectFree() { return true; }

        @Override
        public List<OperatorSemantic> semantics() {
            return Collections.<OperatorSemantic>singletonList(
                    new KeyedSequenceFilterSemantic(0, 1, SequenceKeyDomains.INDUSTRY));
        }

        @Override
        public OperatorInference infer(List<OperatorInputMetadata> inputs) {
            Set<EntityScope> scopes = new LinkedHashSet<EntityScope>();
            for (OperatorInputMetadata input : inputs) scopes.addAll(input.entityScopes());
            return new OperatorInference(inputs.get(0).outputType(), scopes, ValueShape.SEQUENCE);
        }

        @Override
        public Object evaluate(List<Object> arguments) {
            throw new UnsupportedOperationException("not exercised by this test");
        }
    }

    private static final class FakeCardinalityOperator implements OperatorDefinition {
        @Override public String name() { return "myagg"; }
        @Override public int minArguments() { return 1; }
        @Override public int maxArguments() { return 1; }
        @Override public boolean deterministic() { return true; }
        @Override public boolean supportsSequenceView() { return false; }
        @Override public boolean sideEffectFree() { return true; }

        @Override
        public List<OperatorSemantic> semantics() {
            return Collections.<OperatorSemantic>singletonList(new SequenceCardinalitySemantic(0));
        }

        @Override
        public OperatorInference infer(List<OperatorInputMetadata> inputs) {
            return new OperatorInference(DataType.INT, inputs.get(0).entityScopes(), ValueShape.SCALAR);
        }

        @Override
        public Object evaluate(List<Object> arguments) {
            throw new UnsupportedOperationException("not exercised by this test");
        }
    }

    private static final class FlexibleKeyedFilterOperator implements OperatorDefinition {
        @Override public String name() { return "flexfilter"; }
        @Override public int minArguments() { return 2; }
        @Override public int maxArguments() { return 3; }
        @Override public boolean deterministic() { return true; }
        @Override public boolean supportsSequenceView() { return true; }
        @Override public boolean sideEffectFree() { return true; }

        @Override
        public List<OperatorSemantic> semantics() {
            return Collections.<OperatorSemantic>singletonList(
                    new KeyedSequenceFilterSemantic(0, 1, SequenceKeyDomains.INDUSTRY));
        }

        @Override
        public OperatorInference infer(List<OperatorInputMetadata> inputs) {
            Set<EntityScope> scopes = new LinkedHashSet<EntityScope>();
            for (OperatorInputMetadata input : inputs) scopes.addAll(input.entityScopes());
            return new OperatorInference(DataType.EVENT_SEQUENCE, scopes, ValueShape.SEQUENCE);
        }

        @Override
        public Object evaluate(List<Object> arguments) {
            throw new UnsupportedOperationException("not exercised by this test");
        }
    }

    private static final class FlexibleCardinalityOperator implements OperatorDefinition {
        @Override public String name() { return "flexagg"; }
        @Override public int minArguments() { return 1; }
        @Override public int maxArguments() { return 2; }
        @Override public boolean deterministic() { return true; }
        @Override public boolean supportsSequenceView() { return true; }
        @Override public boolean sideEffectFree() { return true; }

        @Override
        public List<OperatorSemantic> semantics() {
            return Collections.<OperatorSemantic>singletonList(new SequenceCardinalitySemantic(0));
        }

        @Override
        public OperatorInference infer(List<OperatorInputMetadata> inputs) {
            Set<EntityScope> scopes = new LinkedHashSet<EntityScope>();
            for (OperatorInputMetadata input : inputs) scopes.addAll(input.entityScopes());
            return new OperatorInference(DataType.INT, scopes, ValueShape.SCALAR);
        }

        @Override
        public Object evaluate(List<Object> arguments) {
            throw new UnsupportedOperationException("not exercised by this test");
        }
    }
}
