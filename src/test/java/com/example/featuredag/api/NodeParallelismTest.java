package com.example.featuredag.api;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.builtin.AbstractBuiltinOperator;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.PhysicalNode;
import com.example.featuredag.physical.PhysicalPlan;
import com.example.featuredag.physical.rewrite.PhysicalRewriteRule;
import com.example.featuredag.runtime.CacheKind;
import com.example.featuredag.runtime.CacheStats;
import com.example.featuredag.runtime.DagRuntime;
import com.example.featuredag.runtime.ExecutionContext;
import com.example.featuredag.runtime.ExecutionDiagnostics;
import com.example.featuredag.runtime.ExecutionPhase;
import com.example.featuredag.runtime.ExecutionResult;
import com.example.featuredag.runtime.ExecutionStatus;
import com.example.featuredag.runtime.ObservabilityOptions;
import com.example.featuredag.runtime.PhysicalExecutor;
import com.example.featuredag.runtime.RuntimeNodeState;
import org.junit.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class NodeParallelismTest {
    private static final String HEAD = "{\"feature_set_name\":\"parallel\",\"version\":\"1\",\"features\":[";
    private static final String INPUTS = "{\"name\":\"x\",\"type\":\"INT\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"y\",\"type\":\"INT\",\"entity_scopes\":[\"USER\"]},";
    private static final String JOIN = HEAD + INPUTS
            + derived("sum", "add(probe(x),probe(y))", "BIGINT", -1) + ","
            + derived("twice", "add(probe(x),probe(x))", "BIGINT", -2) + "]}";
    private static final String SEQUENCES = HEAD
            + "{\"name\":\"ids\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"tags\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"k\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},"
            + derived("count", "get_seq_length(find_indices(ids,k))", "INT", -1) + ","
            + derived("hits", "get_seq_length(find_indices(tags,k))", "INT", -2) + "]}";

    private static String derived(String name, String expr, String type, int dft) {
        return "{\"definition_type\":\"DERIVED\",\"name\":\"" + name + "\",\"type\":\"" + type
                + "\",\"dft\":" + dft + ",\"expression\":\"" + expr + "\"}";
    }

    private static Map<String, List<?>> row(Object x, Object y) {
        Map<String, List<?>> row = new LinkedHashMap<String, List<?>>();
        if (x != null) row.put("x", Collections.singletonList(x));
        if (y != null) row.put("y", Collections.singletonList(y));
        return row;
    }

    private static InitOptions.Builder options(ExecutionEnvironment env, int workers) {
        return InitOptions.builder().environment(env).nodeParallelism(workers)
                .observabilityOptions(ObservabilityOptions.builder().enabled(false).build());
    }

    private static class Probe extends AbstractBuiltinOperator {
        Probe() { super("probe", 1, 1, true, false); }
        @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
            return new OperatorInference(DataType.INT, inputs.get(0).entityScopes(), ValueShape.SCALAR);
        }
        @Override public Object evaluate(List<Object> args) { return args.get(0); }
    }

    @Test public void defaultIsSerialAndInvalidLimitsAreRejected() {
        assertEquals(1, InitOptions.builder().environment(ExecutionEnvironment.OFFLINE).build().nodeParallelism());
        assertThrows(IllegalArgumentException.class, () -> InitOptions.builder().nodeParallelism(0));
        assertThrows(IllegalArgumentException.class, () -> InitOptions.builder().nodeParallelism(-1));
        Thread caller = Thread.currentThread();
        Probe probe = new Probe() {
            @Override public Object evaluate(List<Object> args) {
                assertSame(caller, Thread.currentThread());
                return args.get(0);
            }
        };
        FeatureDagEngine.init(JOIN, InitOptions.builder().environment(ExecutionEnvironment.OFFLINE)
                .addOperatorExtension(probe).build()).generate(new OfflineGenerateRequest("one", row(2, 3)));
    }

    private static void awaitBoth(CountDownLatch entered) {
        entered.countDown();
        try {
            assertTrue("independent nodes did not overlap", entered.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @Test public void independentCallsOverlapAndSharedDependencyRunsOnce() {
        CountDownLatch entered = new CountDownLatch(2);
        AtomicInteger calls = new AtomicInteger();
        Probe probe = new Probe() {
            @Override public Object evaluate(List<Object> args) {
                calls.incrementAndGet();
                awaitBoth(entered);
                return args.get(0);
            }
        };
        FeatureDagEngine engine = FeatureDagEngine.init(JOIN, options(ExecutionEnvironment.OFFLINE, 2)
                .addOperatorExtension(probe).build());
        Map<String, List<?>> result = engine.generate(new OfflineGenerateRequest("one", row(2, 3))).featureValues();
        assertEquals(Collections.singletonList(5L), result.get("sum"));
        assertEquals(Collections.singletonList(4L), result.get("twice"));
        assertEquals(2, calls.get());
    }

    @Test public void operatorsWithoutPurityDeclarationStayOnCaller() {
        Thread caller = Thread.currentThread();
        AtomicInteger calls = new AtomicInteger();
        OperatorDefinition impure = new OperatorDefinition() {
            public String name() { return "probe"; }
            public int minArguments() { return 1; }
            public int maxArguments() { return 1; }
            public boolean deterministic() { return true; }
            public boolean supportsSequenceView() { return false; }
            public OperatorInference infer(List<OperatorInputMetadata> args) { return new Probe().infer(args); }
            public Object evaluate(List<Object> args) {
                assertSame(caller, Thread.currentThread());
                calls.incrementAndGet();
                return args.get(0);
            }
        };
        FeatureDagEngine.init(JOIN, options(ExecutionEnvironment.OFFLINE, 3).addOperatorExtension(impure).build())
                .generate(new OfflineGenerateRequest("impure", row(2, 3)));
        assertEquals(2, calls.get());
    }

    @Test public void releasesOnlyAfterDeepestConsumerAndPreservesTraceOrder() {
        String config = HEAD + INPUTS + derived("deep", "add(add(add(y,1),2),x)", "BIGINT", -1)
                + "," + derived("shallow", "add(x,x)", "BIGINT", -2) + "]}";
        AtomicReference<PhysicalPlan> captured = new AtomicReference<PhysicalPlan>();
        FeatureDagEngine engine = FeatureDagEngine.init(config, options(ExecutionEnvironment.OFFLINE, 4)
                .runtimeTraceObserver((id, plan, result) -> captured.set(plan)).build());
        Map<String, List<?>> values = engine.generate(new OfflineGenerateRequest("r", row(4, 3))).featureValues();
        assertEquals(Collections.singletonList(10L), values.get("deep"));
        assertEquals(Collections.singletonList(8L), values.get("shallow"));
        PhysicalPlan plan = captured.get();
        DagRuntime.BoundPlan bound = new DagRuntime(OperatorRegistry.standard()).bind(plan, 4);
        Map<String, Object> decoded = new LinkedHashMap<String, Object>();
        decoded.put("x", 4);
        decoded.put("y", 3);
        for (boolean retain : new boolean[] {true, false}) {
            ExecutionContext context = ExecutionContext.offlineRow("r", decoded);
            ExecutionResult result = bound.execute(context, retain);
            assertEquals(10L, result.feature("deep").raw());
            assertEquals(8L, result.feature("shallow").raw());
            List<String> order = new ArrayList<String>();
            for (PhysicalNode node : plan.nodes()) {
                order.add(node.physicalNodeId());
                RuntimeNodeState state = result.nodeStates().get(node.physicalNodeId());
                assertEquals(ExecutionStatus.SUCCESS, state.status());
                assertEquals(retain || plan.outputFeatureSlots().containsValue(node.outputSlot()),
                        state.resultHandle() != null);
            }
            assertEquals(order, new ArrayList<String>(result.nodeStates().keySet()));
            if (!retain) assertEquals(new HashSet<String>(plan.outputFeatureSlots().values()),
                    context.resultSlots().keySet());
        }
    }

    @Test public void batchDefaultsIsolateBadRowsAndConcurrentRequests() throws Exception {
        String config = HEAD + INPUTS + derived("sum", "add(x,y)", "BIGINT", -1) + ","
                + derived("product", "mul(x,y)", "BIGINT", -2) + "]}";
        FeatureDagEngine engine = FeatureDagEngine.init(config, options(ExecutionEnvironment.OFFLINE, 3)
                .propagateMissingInputs(true).build());
        ExecutorService clients = Executors.newFixedThreadPool(6);
        try {
            List<Future<?>> futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 100; i++) {
                final int n = i;
                futures.add(clients.submit(() -> {
                    List<Map<String, List<?>>> rows = Arrays.asList(row(null, 2), row("bad", 2),
                            row(n, 3), row(n, null), row(null, null));
                    List<Map<String, List<?>>> result = engine.generateBatch(
                            new OfflineBatchGenerateRequest("shared-id", rows)).rows();
                    assertEquals(5, result.size());
                    for (int j = 0; j < rows.size(); j++) {
                        assertEquals(Collections.singletonList(j == 2 ? n + 3L : -1L), result.get(j).get("sum"));
                        assertEquals(Collections.singletonList(j == 2 ? n * 3L : -2L), result.get(j).get("product"));
                    }
                }));
            }
            for (Future<?> f : futures) f.get(15, TimeUnit.SECONDS);
        } finally {
            clients.shutdownNow();
        }
    }

    @Test public void failureWithoutDefaultKeepsFeatureAndStopsDescendants() {
        String config = HEAD + INPUTS + derived("sum", "add(x,y)", "BIGINT", -1)
                .replace("\"dft\":-1,", "") + "]}";
        AtomicReference<ExecutionResult> trace = new AtomicReference<ExecutionResult>();
        FeatureDagEngine engine = FeatureDagEngine.init(config, options(ExecutionEnvironment.OFFLINE, 3)
                .runtimeTraceObserver((id, plan, result) -> trace.set(result)).build());
        FeatureGenerationException failure = assertThrows(FeatureGenerationException.class,
                () -> engine.generate(new OfflineGenerateRequest("bad", row("bad", 2))));
        assertEquals("sum", failure.featureName());
        for (RuntimeNodeState state : trace.get().nodeStates().values()) {
            assertNotEquals(ExecutionStatus.RUNNING, state.status());
            assertNotEquals(ExecutionStatus.NOT_STARTED, state.status());
        }
        assertEquals(Collections.singletonList(5L),
                engine.generate(new OfflineGenerateRequest("good", row(2, 3))).featureValues().get("sum"));
    }

    @Test public void fatalErrorsKeepIdentityAndPublishFailedNodeAndRequest() {
        for (int parallelism : new int[] {1, 2}) {
            AssertionError fatal = new AssertionError("operator failure");
            AtomicReference<ExecutionDiagnostics> observation = new AtomicReference<ExecutionDiagnostics>();
            AtomicReference<ExecutionResult> trace = new AtomicReference<ExecutionResult>();
            AtomicInteger traceCalls = new AtomicInteger();
            Thread caller = Thread.currentThread();
            Probe failing = new Probe() {
                @Override public Object evaluate(List<Object> args) {
                    if (Integer.valueOf(2).equals(args.get(0))) throw fatal;
                    return args.get(0);
                }
            };
            FeatureDagEngine engine = FeatureDagEngine.init(JOIN, InitOptions.builder()
                    .environment(ExecutionEnvironment.OFFLINE).nodeParallelism(parallelism)
                    .addOperatorExtension(failing).runtimeObserver(observation::set)
                    .runtimeTraceObserver((id, plan, result) -> {
                        assertSame(caller, Thread.currentThread());
                        traceCalls.incrementAndGet();
                        trace.set(result);
                    }).build());
            assertSame(fatal, assertThrows(AssertionError.class,
                    () -> engine.generate(new OfflineGenerateRequest("bad", row(2, 3)))));
            assertEquals(ExecutionStatus.FAILED, observation.get().status());
            assertEquals(ExecutionPhase.RUNTIME, observation.get().failurePhase());
            assertEquals(AssertionError.class.getName(), observation.get().errorType());
            assertEquals(1, traceCalls.get());
            int failures = 0;
            for (RuntimeNodeState state : trace.get().nodeStates().values()) {
                if (state.status() == ExecutionStatus.FAILED) {
                    failures++;
                    assertSame(fatal, state.error());
                } else {
                    assertEquals(ExecutionStatus.SUCCESS, state.status());
                }
            }
            assertEquals(1, failures);
            assertEquals(Collections.singletonList(7L),
                    engine.generate(new OfflineGenerateRequest("good", row(4, 3))).featureValues().get("sum"));
            assertEquals(ExecutionStatus.SUCCESS, observation.get().status());
        }
    }

    @Test public void onlineGroupsAndColumnsMatchSerialWithAndWithoutFusion() {
        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        shared.put("ids", Arrays.asList("a", "a"));
        shared.put("tags", Collections.singletonList("b"));
        Map<String, List<?>> empty = Collections.emptyMap();
        List<Map<String, List<?>>> candidates = Arrays.asList(
                Collections.singletonMap("k", Collections.singletonList("a")), empty,
                Collections.singletonMap("k", Collections.singletonList("b")),
                Collections.singletonMap("k", Collections.singletonList("a")));
        OnlineBatchGenerateRequest batch = new OnlineBatchGenerateRequest("groups", Arrays.asList(
                new OnlineRequestGroup("a", shared, candidates),
                new OnlineRequestGroup("empty", empty, Collections.emptyList()),
                new OnlineRequestGroup("missing", empty, candidates)));
        OnlineColumnarGenerateRequest columnar = new OnlineColumnarGenerateRequest("cols", shared,
                Arrays.asList("1", "2", "3", "4"), Collections.singletonMap("k", Arrays.asList("a", null, "b", "a")));
        for (boolean fusion : new boolean[] {false, true}) {
            AtomicReference<ExecutionResult> a = new AtomicReference<ExecutionResult>();
            AtomicReference<ExecutionResult> b = new AtomicReference<ExecutionResult>();
            FeatureDagEngine serial = FeatureDagEngine.init(SEQUENCES, options(ExecutionEnvironment.ONLINE, 1)
                    .propagateMissingInputs(true).fusionEnabled(fusion)
                    .runtimeTraceObserver((id, plan, result) -> a.set(result)).build());
            FeatureDagEngine parallel = FeatureDagEngine.init(SEQUENCES, options(ExecutionEnvironment.ONLINE, 4)
                    .propagateMissingInputs(true).fusionEnabled(fusion)
                    .runtimeTraceObserver((id, plan, result) -> b.set(result)).build());
            assertEquals(fusion, parallel.describePhysicalPlan().contains("SPECIALIZED/"));
            List<GenerateResult> expected = serial.generateBatch(batch).groupResults();
            List<GenerateResult> actual = parallel.generateBatch(batch).groupResults();
            assertEquals(3, actual.size());
            for (int i = 0; i < 3; i++) {
                assertEquals(expected.get(i).candidateFeatureValues(), actual.get(i).candidateFeatureValues());
            }
            assertEquals(a.get().cacheStats(), b.get().cacheStats());
            assertEquals(serial.generateColumnarResult(columnar).candidateFeatureColumns(),
                    parallel.generateColumnarResult(columnar).candidateFeatureColumns());
            assertEquals(a.get().cacheStats(), b.get().cacheStats());
        }
    }

    @Test public void independentFusedMatchesReadBothHistoriesConcurrently() {
        CountDownLatch entered = new CountDownLatch(2);
        // 借用的历史只在匹配扫描时读取。单候选、单元素保证每条分支只进入一次。
        class History extends AbstractList<String> implements RandomAccess {
            private final String value;
            History(String value) { this.value = value; }
            @Override public int size() { return 1; }
            @Override public String get(int index) {
                assertEquals(0, index);
                awaitBoth(entered);
                return value;
            }
        }
        FeatureDagEngine engine = FeatureDagEngine.init(SEQUENCES, options(ExecutionEnvironment.ONLINE, 2)
                .fusionEnabled(true).propagateMissingInputs(true).build());
        assertEquals(2, engine.describePhysicalPlan().split("SPECIALIZED/sequence-match", -1).length - 1);
        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        shared.put("ids", new History("a"));
        shared.put("tags", new History("b"));
        Map<String, List<?>> candidate = Collections.singletonMap("k", Collections.singletonList("a"));
        Map<String, List<?>> result = engine.generate(OnlineGenerateRequest.borrowed(
                "overlap", shared, Collections.singletonList(candidate))).candidateFeatureValues().get(0);
        assertEquals(Collections.singletonList(1), result.get("count"));
        assertEquals(Collections.singletonList(0), result.get("hits"));
    }

    @Test public void exclusiveExtensionCanUseMutableSlotsAndRequestCache() {
        Thread caller = Thread.currentThread();
        FusionExtension extension = new FusionExtension() {
            private final SequenceMatchFusion delegate = new SequenceMatchFusion();
            public String executorId() { return delegate.executorId(); }
            public List<PhysicalRewriteRule> rules() { return delegate.rules(); }
            public PhysicalExecutor executor() {
                PhysicalExecutor executor = delegate.executor();
                return (node, context, state) -> {
                    assertSame(caller, Thread.currentThread());
                    assertTrue(context.resultSlots().keySet().containsAll(node.inputSlots()));
                    String slot = node.inputSlots().get(1);
                    if (!context.runtimeCache().lookup(CacheKind.SEQUENCE_INDEX, slot, state).hit()) {
                        context.runtimeCache().put(CacheKind.SEQUENCE_INDEX, slot, context.requireSlot(slot), state);
                    }
                    return executor.execute(node, context, state);
                };
            }
        };
        AtomicReference<ExecutionResult> trace = new AtomicReference<ExecutionResult>();
        FeatureDagEngine engine = FeatureDagEngine.init(SEQUENCES, options(ExecutionEnvironment.ONLINE, 4)
                .addFusionExtension(extension)
                .runtimeTraceObserver((id, plan, result) -> trace.set(result)).build());
        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        shared.put("ids", Arrays.asList("a", "a"));
        shared.put("tags", Collections.singletonList("b"));
        for (String key : Arrays.asList("a", "b")) {
            Map<String, List<?>> candidate = Collections.singletonMap("k", Collections.singletonList(key));
            GenerateResult value = engine.generate(new OnlineGenerateRequest(
                    "same-id", shared, Collections.singletonList(candidate)));
            assertEquals(Collections.singletonList(key.equals("a") ? 2 : 0),
                    value.candidateFeatureValues().get(0).get("count"));
            assertEquals(new CacheStats(2, 1, 1, 1), trace.get().cacheStats().get(CacheKind.SEQUENCE_INDEX));
        }
    }
}
