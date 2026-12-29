package com.example.featuredag.runtime;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.FusionExtension;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineBatchGenerateRequest;
import com.example.featuredag.api.OnlineBatchGenerateResult;
import com.example.featuredag.api.OnlineColumnarGenerateRequest;
import com.example.featuredag.api.OnlineColumnarGenerateResult;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.api.OnlineRequestGroup;
import com.example.featuredag.config.FeatureConfigLoader;
import com.example.featuredag.config.FeatureConfigMapper;
import com.example.featuredag.config.MappedFeatureSet;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.logical.LiteralNode;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.CachePolicy;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.ExecutionMode;
import com.example.featuredag.physical.ExecutionStage;
import com.example.featuredag.physical.MaterializationPolicy;
import com.example.featuredag.physical.PhysicalNode;
import com.example.featuredag.physical.PhysicalPlan;
import com.example.featuredag.physical.PhysicalPlanner;
import com.example.featuredag.physical.rewrite.PhysicalRewrite;
import com.example.featuredag.physical.rewrite.PhysicalRewriteRule;
import com.example.featuredag.planning.LogicalDagOptimizer;
import com.example.featuredag.planning.OptimizedLogicalPlan;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** 覆盖在线绑定执行的中间槽/状态值/失败缓存释放，保留索引存储效率与低层默认保留契约。 */
public class OnlineBoundSlotReleaseTest {
    private static final String CONFIG =
            "{\"feature_set_name\":\"online-release\",\"version\":\"1\",\"features\":["
                    + "{\"name\":\"xs\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},"
                    + "{\"name\":\"step1\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"first_element(xs)\",\"output_policy\":\"INTERNAL_ONLY\",\"dft\":-1},"
                    + "{\"name\":\"step2\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(step1,1)\",\"output_policy\":\"INTERNAL_ONLY\"},"
                    + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(step2,2)\",\"dft\":-9}"
                    + "]}";

    @Test
    public void lowLevelBoundOnlinePlanRetainsByDefaultAndReleasesWhenDisabledWhileKeepingIndexedStorage() {
        OperatorRegistry operators = OperatorRegistry.standard();
        MappedFeatureSet mapped = FeatureConfigMapper.map(
                FeatureConfigLoader.load(CONFIG),
                Collections.<String>emptySet(),
                Collections.<String, Set<EntityScope>>emptyMap());
        LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), operators)
                .build(mapped.definitions(), mapped.targetFeatures());
        PhysicalPlan plan = new PhysicalPlanner(operators).plan(
                new LogicalDagOptimizer(operators).analyze(dag), ExecutionEnvironment.ONLINE, "bound-release");
        DagRuntime runtime = new DagRuntime(
                operators, PhysicalExecutorRegistry.standard(SequenceIndexRegistry.standard()), true);
        DagRuntime.BoundOnlinePlan bound = runtime.bindOnline(plan);

        List<Map<String, Object>> candidates = Arrays.asList(
                Collections.<String, Object>singletonMap("xs", Arrays.<Object>asList(10, 20)),
                Collections.<String, Object>singletonMap("xs", Collections.emptyList()),
                Collections.<String, Object>emptyMap());
        Set<String> rootSlots = new HashSet<String>(plan.outputFeatureSlots().values());

        // 低层无参入口默认保留中间槽与状态值，且使用索引数组存储
        ExecutionContext retainedCtx = ExecutionContext.onlineRequest(
                "retain-default", Collections.<String, Object>emptyMap(), candidates);
        ExecutionResult retainedResult = bound.execute(retainedCtx);
        assertTrue(retainedCtx.usesIndexedStorage());
        CandidateVectorValue retainedOut = (CandidateVectorValue) retainedResult.feature("out");
        assertEquals(Arrays.<Object>asList(Long.valueOf(13L), Long.valueOf(2L), Integer.valueOf(-9)), retainedOut.values());
        for (PhysicalNode node : plan.nodes()) {
            assertNotNull("default execute should retain slot " + node.outputSlot(),
                    retainedCtx.result(node.outputSlot()));
            assertNotNull("default execute should retain node state result " + node.physicalNodeId(),
                    retainedResult.nodeStates().get(node.physicalNodeId()).resultHandle());
        }
        assertTrue(retainedCtx.batchFailureCheckCount() > 0);

        // 显式关闭保留：释放非根中间槽、状态值、缺失标记与失败检查缓存，仍保留索引数组存储与根槽
        ExecutionContext releasedCtx = ExecutionContext.onlineRequest(
                "release-opt", Collections.<String, Object>emptyMap(), candidates);
        ExecutionResult releasedResult = bound.execute(releasedCtx, false);
        assertTrue("release path must keep indexed storage without collapsing to Map",
                releasedCtx.usesIndexedStorage());
        CandidateVectorValue releasedOut = (CandidateVectorValue) releasedResult.feature("out");
        assertEquals(retainedOut.values(), releasedOut.values());
        assertEquals(0, releasedCtx.batchFailureCheckCount());

        for (PhysicalNode node : plan.nodes()) {
            RuntimeNodeState state = releasedResult.nodeStates().get(node.physicalNodeId());
            assertEquals(ExecutionStatus.SUCCESS, state.status());
            if (rootSlots.contains(node.outputSlot())) {
                assertNotNull("root slot must remain", releasedCtx.result(node.outputSlot()));
                assertNotNull("root state result must remain", state.resultHandle());
            } else {
                assertNull("intermediate slot must be released: " + node.outputSlot(),
                        releasedCtx.result(node.outputSlot()));
                assertNull("intermediate state result must be released: " + node.physicalNodeId(),
                        state.resultHandle());
                assertNull("intermediate missing slot must be cleared: " + node.outputSlot(),
                        releasedCtx.missingRows(node.outputSlot()));
            }
        }
    }

    @Test
    public void publicOnlineEntriesReleaseIntermediateValuesWhenUnobservedAndRetainWhenObservedOrTraced() {
        AtomicReference<ExecutionContext> capturedContext = new AtomicReference<ExecutionContext>();
        AtomicReference<PhysicalNode> capturedNode = new AtomicReference<PhysicalNode>();
        ContextProbeFusion probe = new ContextProbeFusion(capturedContext, capturedNode);

        // 1. 默认无观测无 trace：公共单请求、列式（行/列输出）、分组批均按最后使用位置释放并保留索引存储
        FeatureDagEngine quietEngine = FeatureDagEngine.init(
                CONFIG,
                InitOptions.builder()
                        .environment(ExecutionEnvironment.ONLINE)
                        .propagateMissingInputs(true)
                        .addFusionExtension(probe)
                        .build());
        assertTrue(quietEngine.describePhysicalPlan().contains("SPECIALIZED/context-probe-add2"));

        List<Map<String, List<?>>> rowCandidates = Arrays.asList(
                Collections.<String, List<?>>singletonMap("xs", Arrays.<Object>asList(10, 20)),
                Collections.<String, List<?>>singletonMap("xs", Collections.emptyList()),
                Collections.<String, List<?>>emptyMap());

        // 1a. 在线单请求 generate
        capturedContext.set(null);
        GenerateResult single = quietEngine.generate(new OnlineGenerateRequest(
                "single-quiet", Collections.<String, List<?>>emptyMap(), rowCandidates));
        assertEquals(Collections.<Object>singletonList(Long.valueOf(13L)), single.candidateFeatureValues().get(0).get("out"));
        assertEquals(Collections.<Object>singletonList(Long.valueOf(2L)), single.candidateFeatureValues().get(1).get("out"));
        assertEquals(Collections.<Object>singletonList(Integer.valueOf(-9)), single.candidateFeatureValues().get(2).get("out"));
        assertReleasedContext(capturedContext.get(), capturedNode.get());

        // 1b. 在线列式 generateColumnar 和 generateColumnarResult
        OnlineColumnarGenerateRequest columnarRequest = OnlineColumnarGenerateRequest.borrowed(
                "col-quiet",
                Collections.<String, List<?>>emptyMap(),
                Arrays.asList("c0", "c1", "c2"),
                Collections.<String, List<?>>singletonMap(
                        "xs", Arrays.<Object>asList(Arrays.<Object>asList(10, 20), Collections.emptyList(), null)));
        capturedContext.set(null);
        GenerateResult columnar = quietEngine.generateColumnar(columnarRequest);
        assertEquals(single.candidateFeatureValues(), columnar.candidateFeatureValues());
        assertReleasedContext(capturedContext.get(), capturedNode.get());

        capturedContext.set(null);
        OnlineColumnarGenerateResult columnarOut = quietEngine.generateColumnarResult(columnarRequest);
        assertEquals(Arrays.<Object>asList(Long.valueOf(13L), Long.valueOf(2L), Integer.valueOf(-9)),
                columnarOut.candidateFeatureColumns().get("out"));
        assertReleasedContext(capturedContext.get(), capturedNode.get());

        // 1c. 在线分组批 generateBatch
        capturedContext.set(null);
        OnlineBatchGenerateResult grouped = quietEngine.generateBatch(new OnlineBatchGenerateRequest(
                "batch-quiet",
                Arrays.asList(
                        new OnlineRequestGroup("g0", Collections.<String, List<?>>emptyMap(), rowCandidates.subList(0, 2)),
                        new OnlineRequestGroup("g1", Collections.<String, List<?>>emptyMap(), rowCandidates.subList(2, 3)))));
        assertEquals(single.candidateFeatureValues().get(0), grouped.groupResults().get(0).candidateFeatureValues().get(0));
        assertEquals(single.candidateFeatureValues().get(1), grouped.groupResults().get(0).candidateFeatureValues().get(1));
        assertEquals(single.candidateFeatureValues().get(2), grouped.groupResults().get(1).candidateFeatureValues().get(0));
        assertReleasedContext(capturedContext.get(), capturedNode.get());

        // 2. 开启 RuntimeObserver 时保留中间结果以统计源序列指标；热关闭后恢复释放
        InMemoryRuntimeObserver observer = new InMemoryRuntimeObserver(4);
        RuntimeObservabilityController controller = new RuntimeObservabilityController(
                ObservabilityOptions.builder().enabled(true).sampleRate(1.0).build());
        FeatureDagEngine observedEngine = FeatureDagEngine.init(
                CONFIG,
                InitOptions.builder()
                        .environment(ExecutionEnvironment.ONLINE)
                        .propagateMissingInputs(true)
                        .observabilityController(controller)
                        .runtimeObserver(observer)
                        .addFusionExtension(probe)
                        .build());

        capturedContext.set(null);
        observedEngine.generate(new OnlineGenerateRequest(
                "obs-on", Collections.<String, List<?>>emptyMap(), rowCandidates));
        assertTrue(capturedContext.get().usesIndexedStorage());
        assertNotNull(capturedContext.get().result("slot:1"));
        assertEquals(2, observer.latest().sourceSequenceCount());
        assertEquals(2L, observer.latest().sourceSequenceElementCount());

        controller.setEnabled(false);
        capturedContext.set(null);
        observedEngine.generate(new OnlineGenerateRequest(
                "obs-off", Collections.<String, List<?>>emptyMap(), rowCandidates));
        assertReleasedContext(capturedContext.get(), capturedNode.get());

        // 3. 开启 RuntimeTraceObserver 时保留全部中间状态值
        final AtomicReference<ExecutionResult> traced = new AtomicReference<ExecutionResult>();
        FeatureDagEngine tracedEngine = FeatureDagEngine.init(
                CONFIG,
                InitOptions.builder()
                        .environment(ExecutionEnvironment.ONLINE)
                        .propagateMissingInputs(true)
                        .runtimeTraceObserver(new RuntimeTraceObserver() {
                            @Override
                            public void onExecutionFinished(String executionId, PhysicalPlan plan, ExecutionResult result) {
                                traced.set(result);
                            }
                        })
                        .addFusionExtension(probe)
                        .build());
        capturedContext.set(null);
        tracedEngine.generate(new OnlineGenerateRequest(
                "trace-on", Collections.<String, List<?>>emptyMap(), rowCandidates));
        assertTrue(capturedContext.get().usesIndexedStorage());
        assertNotNull(traced.get());
        for (RuntimeNodeState state : traced.get().nodeStates().values()) {
            assertNotNull("trace mode must retain resultHandle for " + state.physicalNodeId(),
                    state.resultHandle());
        }
    }

    private static void assertReleasedContext(ExecutionContext context, PhysicalNode probeNode) {
        assertNotNull(context);
        assertNotNull(probeNode);
        assertTrue("bound online execution must preserve indexed storage", context.usesIndexedStorage());
        assertEquals(0, context.batchFailureCheckCount());
        // 探测节点自身的输出槽为非根槽，在根 FEATURE_OUTPUT 后也应已释放；上游 slot:1..probe 均应释放
        assertNull(context.result("slot:1"));
        assertNull(context.result(probeNode.outputSlot()));
        assertNull(context.nodeStates().get(probeNode.physicalNodeId()).resultHandle());
        assertEquals(ExecutionStatus.SUCCESS, context.nodeStates().get(probeNode.physicalNodeId()).status());
        assertNull(context.missingRows("slot:1"));
    }

    /** 仅匹配 add(step2, 2) 并在不物化 resultSlots Map 的前提下捕获 ExecutionContext。 */
    private static final class ContextProbeFusion implements FusionExtension {
        private static final String EXECUTOR_ID = "context-probe-add2";
        private final AtomicReference<ExecutionContext> capturedContext;
        private final AtomicReference<PhysicalNode> capturedNode;

        private ContextProbeFusion(
                AtomicReference<ExecutionContext> capturedContext,
                AtomicReference<PhysicalNode> capturedNode) {
            this.capturedContext = capturedContext;
            this.capturedNode = capturedNode;
        }

        @Override
        public List<PhysicalRewriteRule> rules() {
            return Collections.<PhysicalRewriteRule>singletonList(new PhysicalRewriteRule() {
                @Override public String ruleId() { return "context-probe-add2"; }
                @Override public int priority() { return 500; }

                @Override
                public Optional<PhysicalRewrite> match(
                        OptimizedLogicalPlan optimized,
                        String rootNodeId,
                        ExecutionEnvironment environment,
                        OperatorRegistry operators) {
                    if (environment != ExecutionEnvironment.ONLINE) return Optional.empty();
                    LogicalNode node = optimized.dag().node(rootNodeId);
                    if (!(node instanceof OperatorNode)) return Optional.empty();
                    OperatorNode op = (OperatorNode) node;
                    if (!"add".equals(op.operatorName()) || op.inputs().size() != 2) return Optional.empty();
                    LogicalNode right = optimized.dag().node(op.inputs().get(1).nodeId());
                    if (!(right instanceof LiteralNode) || !Integer.valueOf(2).equals(((LiteralNode) right).value())) {
                        return Optional.empty();
                    }
                    return Optional.of(new PhysicalRewrite(
                            ruleId(),
                            priority(),
                            1L,
                            rootNodeId,
                            Collections.singletonList(rootNodeId),
                            Arrays.asList(op.inputs().get(0).nodeId(), op.inputs().get(1).nodeId()),
                            EXECUTOR_ID,
                            ExecutionStage.CANDIDATE_BATCH,
                            ExecutionMode.BATCH,
                            CachePolicy.NONE,
                            MaterializationPolicy.LAZY,
                            true,
                            Collections.<String, Object>emptyMap()));
                }
            });
        }

        @Override public String executorId() { return EXECUTOR_ID; }
        @Override public boolean supportsBorrowedSequences() { return true; }

        @Override
        public PhysicalExecutor executor() {
            return new PhysicalExecutor() {
                @Override
                public ValueHandle execute(PhysicalNode node, ExecutionContext context, RuntimeNodeState state) {
                    capturedContext.set(context);
                    capturedNode.set(node);
                    ValueHandle left = context.requireSlot(node.inputSlots().get(0));
                    ValueHandle right = context.requireSlot(node.inputSlots().get(1));
                    long addend = ((Number) right.raw()).longValue();
                    int count = context.candidateCount();
                    List<Object> output = new ArrayList<Object>(count);
                    for (int i = 0; i < count; i++) {
                        if (context.isMissing(node.outputSlot(), i)) {
                            output.add(null);
                            continue;
                        }
                        Object value = left instanceof CandidateBatchValue
                                ? ((CandidateBatchValue) left).valueAt(i)
                                : ((CandidateVectorValue) left).valueAt(i);
                        if (PhysicalExecutor.isFailure(value)) {
                            output.add(value);
                        } else {
                            output.add(Long.valueOf(((Number) value).longValue() + addend));
                        }
                    }
                    return context.isOnlineBatch()
                            ? CandidateBatchValue.owned(output, ValueShape.SCALAR)
                            : CandidateVectorValue.owned(output);
                }
            };
        }
    }
}
