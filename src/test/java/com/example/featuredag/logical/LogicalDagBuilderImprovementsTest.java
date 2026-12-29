package com.example.featuredag.logical;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.config.FeatureConfigLoader;
import com.example.featuredag.config.FeatureConfigMapper;
import com.example.featuredag.config.FeatureSetConfig;
import com.example.featuredag.config.MappedFeatureSet;
import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.definition.OutputPolicy;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.expression.AstNode;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.PhysicalPlan;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 覆盖纯度敏感 CSE 去重、5000 层跨特征链迭代构图与初始化期共享表达式解析。 */
public class LogicalDagBuilderImprovementsTest {
    @Test
    public void cseDeduplicatesOnlyDeterministicAndSideEffectFreeOperatorsWhileReusingNamedFeatures() {
        final AtomicInteger pureCalls = new AtomicInteger();
        final AtomicInteger nonDetCalls = new AtomicInteger();
        final AtomicInteger sideEffectCalls = new AtomicInteger();

        OperatorDefinition pureOp = countingOp("pure_op", true, true, pureCalls);
        OperatorDefinition nonDetOp = countingOp("nondet_op", false, true, nonDetCalls);
        OperatorDefinition sideEffectOp = countingOp("side_op", true, false, sideEffectCalls);

        String config = "{\"feature_set_name\":\"cse-purity\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"p1\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"pure_op(x)\"},"
                + "{\"name\":\"p2\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"pure_op(x)\"},"
                + "{\"name\":\"nd1\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"nondet_op(x)\"},"
                + "{\"name\":\"nd2\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"nondet_op(x)\"},"
                + "{\"name\":\"se1\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"side_op(x)\"},"
                + "{\"name\":\"se2\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"side_op(x)\"},"
                + "{\"name\":\"nd_named\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"nondet_op(x)\",\"output_policy\":\"INTERNAL_ONLY\"},"
                + "{\"name\":\"nd_reused_a\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(nd_named,nd_named)\"},"
                + "{\"name\":\"nd_reused_b\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(nd_named,1)\"},"
                + "{\"name\":\"nd_wrap_a\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(nondet_op(x),1)\"},"
                + "{\"name\":\"nd_wrap_b\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(nondet_op(x),1)\"}"
                + "]}";

        OperatorRegistry registry = OperatorRegistry.standard()
                .register(pureOp)
                .register(nonDetOp)
                .register(sideEffectOp);
        MappedFeatureSet mapped = FeatureConfigMapper.map(
                FeatureConfigLoader.load(config), Collections.<String>emptySet(),
                Collections.<String, Set<EntityScope>>emptyMap());
        LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), registry)
                .build(mapped.definitions(), mapped.targetFeatures());

        assertEquals(dag.featureOutput("p1").producerNodeId(), dag.featureOutput("p2").producerNodeId());
        assertNotEquals(dag.featureOutput("nd1").producerNodeId(), dag.featureOutput("nd2").producerNodeId());
        assertNotEquals(dag.featureOutput("se1").producerNodeId(), dag.featureOutput("se2").producerNodeId());
        assertNotEquals(dag.featureOutput("nd_wrap_a").producerNodeId(), dag.featureOutput("nd_wrap_b").producerNodeId());

        // 同一具名特征即使封装了非确定算子，被多处引用仍复用同一个特征节点
        LogicalNode reusedAdd = dag.node(dag.featureOutput("nd_reused_a").producerNodeId());
        assertEquals("feature:nd_named", reusedAdd.inputs().get(0).nodeId());
        assertEquals("feature:nd_named", reusedAdd.inputs().get(1).nodeId());
        LogicalNode reusedB = dag.node(dag.featureOutput("nd_reused_b").producerNodeId());
        assertEquals("feature:nd_named", reusedB.inputs().get(0).nodeId());

        FeatureDagEngine engine = FeatureDagEngine.init(
                config,
                InitOptions.builder()
                        .environment(ExecutionEnvironment.OFFLINE)
                        .addOperatorExtension(pureOp)
                        .addOperatorExtension(nonDetOp)
                        .addOperatorExtension(sideEffectOp)
                        .build());
        GenerateResult result = engine.generate(new OfflineGenerateRequest(
                "r1", Collections.<String, List<?>>singletonMap("x", Collections.<Object>singletonList(10))));

        assertEquals(1, pureCalls.get());
        // nd1, nd2, nd_named(复用), nd_wrap_a, nd_wrap_b 共 5 次
        assertEquals(5, nonDetCalls.get());
        // se1, se2 共 2 次
        assertEquals(2, sideEffectCalls.get());
        assertEquals(result.featureValues().get("p1"), result.featureValues().get("p2"));
        assertNotEquals(result.featureValues().get("nd1"), result.featureValues().get("nd2"));
        assertNotEquals(result.featureValues().get("se1"), result.featureValues().get("se2"));
        long ndNamedVal = ((Number) result.featureValues().get("nd_reused_b").get(0)).longValue() - 1L;
        assertEquals(Long.valueOf(ndNamedVal * 2L), result.featureValues().get("nd_reused_a").get(0));
    }

    @Test
    public void deep5000CrossFeatureChainBuildsAndRunsUnder1MbStack() throws Throwable {
        final int depth = 5000;
        final String config = buildChainConfig(depth, false);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();

        Thread worker = new Thread(null, new Runnable() {
            @Override
            public void run() {
                try {
                    String terminal = "f" + depth;
                    FeatureDagEngine offline = FeatureDagEngine.init(
                            config,
                            InitOptions.builder()
                                    .environment(ExecutionEnvironment.OFFLINE)
                                    .targetFeatures(Collections.singleton(terminal))
                                    .build());
                    GenerateResult offResult = offline.generate(new OfflineGenerateRequest(
                            "deep-off",
                            Collections.<String, List<?>>singletonMap("f0", Collections.<Object>singletonList(0))));
                    assertEquals(Collections.<Object>singletonList(Long.valueOf(depth)),
                            offResult.featureValues().get(terminal));

                    FeatureDagEngine online = FeatureDagEngine.init(
                            config,
                            InitOptions.builder()
                                    .environment(ExecutionEnvironment.ONLINE)
                                    .targetFeatures(Collections.singleton(terminal))
                                    .build());
                    GenerateResult onResult = online.generate(new OnlineGenerateRequest(
                            "deep-on",
                            Collections.<String, List<?>>singletonMap("f0", Collections.<Object>singletonList(7)),
                            Collections.<Map<String, List<?>>>emptyList()));
                    assertEquals(Collections.<Object>singletonList(Long.valueOf(depth + 7L)),
                            onResult.featureValues().get(terminal));

                    // 验证命名参数与 canonical 常量去重以及拓扑序保持
                    String namedConfig = buildChainConfig(depth, true);
                    MappedFeatureSet mapped = FeatureConfigMapper.map(
                            FeatureConfigLoader.load(namedConfig),
                            Collections.singleton(terminal),
                            Collections.<String, Set<EntityScope>>emptyMap());
                    LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), OperatorRegistry.standard())
                            .build(mapped.definitions(), mapped.targetFeatures());
                    int literalCount = 0;
                    for (LogicalNode node : dag.nodes().values()) {
                        if (node instanceof LiteralNode) literalCount++;
                    }
                    assertEquals(1, literalCount);
                    assertEquals("feature:" + terminal,
                            dag.topologicalOrder().get(dag.topologicalOrder().size() - 1));
                } catch (Throwable error) {
                    failure.set(error);
                }
            }
        }, "deep-chain-1m", 1024L * 1024L);
        worker.start();
        worker.join();
        if (failure.get() != null) {
            throw failure.get();
        }
    }

    @Test
    public void iterativeBuilderPreservesCycleDiagnosticsIncludingDeepChainCycle() throws Throwable {
        List<FeatureDefinition> smallCycle = Arrays.asList(
                FeatureDefinition.derived("a", DataType.INT, "add(b,1)", OutputPolicy.OUTPUT),
                FeatureDefinition.derived("b", DataType.INT, "add(c,1)", OutputPolicy.OUTPUT),
                FeatureDefinition.derived("c", DataType.INT, "add(a,1)", OutputPolicy.OUTPUT));
        DagBuildException smallErr = assertThrows(DagBuildException.class, new org.junit.function.ThrowingRunnable() {
            @Override
            public void run() {
                new LogicalDagBuilder(new ExpressionParser(), OperatorRegistry.standard())
                        .build(smallCycle, Collections.singleton("a"));
            }
        });
        assertTrue(smallErr.getMessage(),
                smallErr.getMessage().contains("Feature dependency cycle detected: a -> b -> c -> a"));

        final int depth = 3000;
        final List<FeatureDefinition> deepCycle = new ArrayList<FeatureDefinition>(depth + 1);
        deepCycle.add(FeatureDefinition.derived("f0", DataType.INT, "add(f" + depth + ",1)", OutputPolicy.OUTPUT));
        for (int i = 1; i <= depth; i++) {
            deepCycle.add(FeatureDefinition.derived("f" + i, DataType.INT, "add(f" + (i - 1) + ",1)", OutputPolicy.OUTPUT));
        }
        final AtomicReference<Throwable> unexpected = new AtomicReference<Throwable>();
        Thread worker = new Thread(null, new Runnable() {
            @Override
            public void run() {
                try {
                    DagBuildException err = assertThrows(DagBuildException.class, new org.junit.function.ThrowingRunnable() {
                        @Override
                        public void run() {
                            new LogicalDagBuilder(new ExpressionParser(), OperatorRegistry.standard())
                                    .build(deepCycle, Collections.singleton("f" + depth));
                        }
                    });
                    assertTrue(err.getMessage(), err.getMessage().contains("Feature dependency cycle detected:"));
                    assertTrue(err.getMessage(), err.getMessage().contains("f" + depth + " -> f" + (depth - 1)));
                } catch (Throwable error) {
                    unexpected.set(error);
                }
            }
        }, "deep-cycle-1m", 1024L * 1024L);
        worker.start();
        worker.join();
        if (unexpected.get() != null) {
            throw unexpected.get();
        }
    }

    @Test
    public void initializationSharesSingleParseWithoutRetainingAstInPlanOrEngine() {
        String config = "{\"feature_set_name\":\"shared-parse\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"a\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(x,1)\"},"
                + "{\"name\":\"b\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(a,2)\"},"
                + "{\"name\":\"dup\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(x,1)\"}"
                + "]}";
        FeatureSetConfig parsedConfig = FeatureConfigLoader.load(config);
        Map<String, AstNode> sharedAsts = new HashMap<String, AstNode>();
        MappedFeatureSet mapped = FeatureConfigMapper.map(
                parsedConfig,
                Collections.<String>emptySet(),
                Collections.<String, Set<EntityScope>>emptyMap(),
                Collections.singleton(EntityScope.USER),
                sharedAsts);
        assertEquals(2, sharedAsts.size());
        assertTrue(sharedAsts.containsKey("add(x,1)"));
        assertTrue(sharedAsts.containsKey("add(a,2)"));

        // 传入 null ExpressionParser 证明逻辑构图完全复用共享解析结果，零二次 parse
        LogicalDag reusedDag = new LogicalDagBuilder(null, OperatorRegistry.standard())
                .build(mapped.definitions(), mapped.targetFeatures(), sharedAsts);
        // 低层既有入口继续可用
        LogicalDag lowLevelDag = new LogicalDagBuilder(new ExpressionParser(), OperatorRegistry.standard())
                .build(mapped.definitions(), mapped.targetFeatures());
        assertEquals(lowLevelDag.topologicalOrder(), reusedDag.topologicalOrder());

        // 不可达启用特征的禁用引用和语法错误仍在配置校验期 fail-fast
        final String disabledRefConfig = "{\"feature_set_name\":\"disabled-ref\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"dead\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"to_use\":false},"
                + "{\"name\":\"wanted\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(x,1)\"},"
                + "{\"name\":\"unused\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(dead,1)\"}"
                + "]}";
        assertThrows(IllegalArgumentException.class, new org.junit.function.ThrowingRunnable() {
            @Override
            public void run() {
                FeatureConfigMapper.map(
                        FeatureConfigLoader.load(disabledRefConfig),
                        Collections.singleton("wanted"),
                        Collections.<String, Set<EntityScope>>emptyMap());
            }
        });

        final String brokenUnusedConfig = "{\"feature_set_name\":\"broken-unused\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"x\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"wanted\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(x,1)\"},"
                + "{\"name\":\"unused\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(x,\"}"
                + "]}";
        assertThrows(RuntimeException.class, new org.junit.function.ThrowingRunnable() {
            @Override
            public void run() {
                FeatureConfigMapper.map(
                        FeatureConfigLoader.load(brokenUnusedConfig),
                        Collections.singleton("wanted"),
                        Collections.<String, Set<EntityScope>>emptyMap());
            }
        });

        // C3：AST 不进入 MappedFeatureSet、LogicalDag、PhysicalPlan 或 FeatureDagEngine
        assertNoAstFields(MappedFeatureSet.class);
        assertNoAstFields(LogicalDag.class);
        assertNoAstFields(PhysicalPlan.class);
        assertNoAstFields(FeatureDagEngine.class);
    }

    private static void assertNoAstFields(Class<?> type) {
        for (Field field : type.getDeclaredFields()) {
            assertFalse(type.getSimpleName() + "." + field.getName() + " should not reference AstNode",
                    AstNode.class.isAssignableFrom(field.getType())
                            || field.getGenericType().toString().contains("AstNode"));
        }
    }

    private static String buildChainConfig(int depth, boolean namedArgs) {
        StringBuilder json = new StringBuilder(depth * 96);
        json.append("{\"feature_set_name\":\"deep-chain\",\"version\":\"1\",\"features\":[")
                .append("{\"name\":\"f0\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"entity_scopes\":[\"USER\"]}");
        for (int i = 1; i <= depth; i++) {
            String expr = namedArgs && (i % 2 == 0)
                    ? "add(addend=1,value=f" + (i - 1) + ")"
                    : "add(f" + (i - 1) + ",1)";
            json.append(",{\"name\":\"f").append(i)
                    .append("\",\"definition_type\":\"DERIVED\",\"type\":\"BIGINT\",\"expression\":\"")
                    .append(expr).append("\"}");
        }
        json.append("]}");
        return json.toString();
    }

    private static OperatorDefinition countingOp(
            final String name,
            final boolean deterministic,
            final boolean sideEffectFree,
            final AtomicInteger counter) {
        return new OperatorDefinition() {
            @Override public String name() { return name; }
            @Override public int minArguments() { return 1; }
            @Override public int maxArguments() { return 1; }
            @Override public boolean deterministic() { return deterministic; }
            @Override public boolean sideEffectFree() { return sideEffectFree; }
            @Override public boolean supportsSequenceView() { return false; }

            @Override
            public OperatorInference infer(List<OperatorInputMetadata> inputs) {
                return new OperatorInference(
                        DataType.INT,
                        new LinkedHashSet<EntityScope>(inputs.get(0).entityScopes()),
                        ValueShape.SCALAR);
            }

            @Override
            public Object evaluate(List<Object> arguments) {
                int call = counter.incrementAndGet();
                return Integer.valueOf(((Number) arguments.get(0)).intValue() + call);
            }
        };
    }
}
