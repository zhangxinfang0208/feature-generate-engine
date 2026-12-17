package com.example.featuredag.api;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.ComputationGranularity;
import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.CacheKind;
import com.example.featuredag.runtime.CacheStats;
import com.example.featuredag.runtime.RuntimeNodeState;
import com.example.featuredag.runtime.RuntimeTraceObserver;
import com.example.featuredag.runtime.RuntimeTracePrinter;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.*;

public class ElementWiseReuseTest {
    private static final String A = "slice_by_indices(xs,a)";
    private static final String B = "slice_by_indices(xs,b)";
    private static final String RULE = "rewriteRuleId=sequence-element-wise";
    private static final String BASE = "{\"feature_set_name\":\"positions\",\"version\":\"1\",\"features\":["
            + base("xs", "USER", "SEQUENCE", "BIGINT") + base("ys", "USER", "SEQUENCE", "BIGINT")
            + base("factor", "SCENE", "SCALAR", "BIGINT") + base("item", "ITEM", "SCALAR", "BIGINT")
            + base("a", "ITEM", "SEQUENCE", "INT") + base("b", "ITEM", "SEQUENCE", "INT")
            + base("local", "ITEM", "SEQUENCE", "BIGINT");
    private static final List<Map<String,List<?>>> ROWS = Arrays.asList(
            row(Arrays.asList(2,0,2), Arrays.asList(0,1)), row(Arrays.asList(1,2), Arrays.asList(2,1,2)));

    private static String base(String name, String scope, String shape, String type) {
        return "{\"name\":\"" + name + "\",\"definition_type\":\"BASE\",\"type\":\"" + type
                + "\",\"entity_scopes\":[\"" + scope + "\"],\"value_shape\":\"" + shape + "\"},";
    }

    private static String out(String name, String expr) {
        return "{\"name\":\"" + name + "\",\"definition_type\":\"DERIVED\",\"type\":\"BIGINT\","
                + "\"value_shape\":\"SEQUENCE\",\"dft\":-99,\"expression\":\"" + expr + "\"}";
    }

    private static Map<String,List<?>> row(List<Integer> a, List<Integer> b) {
        Map<String,List<?>> row = new LinkedHashMap<String,List<?>>();
        if (a != null) row.put("a", a);
        row.put("b", b);
        row.put("item", Collections.singletonList(4L));
        row.put("local", Arrays.asList(11L,12L,13L));
        return row;
    }

    private static Map<String,List<?>> data(long factor) {
        Map<String,List<?>> shared = new LinkedHashMap<String,List<?>>();
        shared.put("xs", Arrays.asList(2L,3L,5L));
        shared.put("ys", Arrays.asList(12L,13L,15L));
        shared.put("factor", Collections.singletonList(factor));
        return shared;
    }

    private static FeatureDagEngine engine(String outputs, boolean fusion, RuntimeTraceObserver trace,
            OperatorDefinition... extensions) {
        return FeatureDagEngine.init(BASE + outputs + "]}", InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .fusionEnabled(fusion).propagateMissingInputs(true).runtimeTraceObserver(trace)
                .operatorExtensions(Arrays.asList(extensions)).build());
    }

    private static OnlineGenerateRequest request() {
        return new OnlineGenerateRequest("r", data(10), ROWS);
    }

    private static final class Probe {
        int visits, computed, hits, tables;
        String trace;
        final RuntimeTraceObserver observer = (id, plan, result) -> {
            for (RuntimeNodeState state : result.nodeStates().values()) {
                CacheStats stats = state.cacheStats().get(CacheKind.ELEMENT_WISE);
                if (stats == null) continue;
                visits += state.dedupInputCount();
                computed += state.uniqueInputCount();
                hits += stats.hits();
                tables += stats.puts();
            }
            trace = RuntimeTracePrinter.print(id, plan, result);
        };
    }

    private static List<Map<String,List<?>>> compare(String outputs, OnlineGenerateRequest input, Probe probe) {
        FeatureDagEngine fused = engine(outputs, true, probe.observer);
        FeatureDagEngine plain = engine(outputs, false, RuntimeTraceObserver.NOOP);
        assertTrue(fused.describePhysicalPlan(), fused.describePhysicalPlan().contains(RULE));
        assertFalse(plain.describePhysicalPlan().contains(RULE));
        GenerateResult expected = plain.generate(input);
        GenerateResult actual = fused.generate(input);
        assertEquals(expected.featureValues(), actual.featureValues());
        assertEquals(expected.candidateFeatureValues(), actual.candidateFeatureValues());
        return actual.candidateFeatureValues();
    }

    @Test public void differentFiltersReuseOneCompositeFunctionAndKeepOrderAndDuplicates() {
        String expr = "to_bigint(div(mul(add(%s,1),factor),2))";
        String outputs = out("x",String.format(expr,A)) + "," + out("y",String.format(expr,B));
        Probe p = new Probe();
        List<Map<String,List<?>>> values = compare(outputs,request(),p);
        assertEquals(Arrays.asList(30L,15L,30L),values.get(0).get("x"));
        assertEquals(Arrays.asList(15L,20L),values.get(0).get("y"));
        assertEquals(10,p.visits);
        assertEquals(3,p.computed);
        assertEquals(1,p.hits);
        assertEquals(1,p.tables);
        assertTrue(p.trace.contains("elementPositions=5"));
        assertTrue(p.trace.contains("elementComputed=0"));
    }

    @Test public void distinctFunctionsArgumentsAndViewsCannotCollide() {
        String first = out("x", "sub(factor," + A + ")") + ",";
        for (String other : Arrays.asList("sub(" + B + ",factor)", "add(factor," + B + ")",
                "sub(9," + B + ")", "sub(factor,slice_by_indices(ys,b))",
                "sub(factor,slice_by_indices(slice_by_indices(xs,[2,1,0]),b))")) {
            Probe p = new Probe();
            compare(first + out("y",other),request(),p);
            assertEquals(other,6,p.computed);
            assertEquals(other,2,p.tables);
        }
    }

    @Test public void selectionAndSharedParameterMustBothBeSafe() {
        for (String expr : Arrays.asList("add(" + A + ",item)", "mul(" + A + "," + B + ")",
                "mul(slice_by_indices(local,a),factor)", "add(slice_by_indices(xs,[0,1]),factor)")) {
            String outputs = out("x",expr);
            FeatureDagEngine fused = engine(outputs,true,RuntimeTraceObserver.NOOP);
            assertFalse(expr,fused.describePhysicalPlan().contains(RULE));
            assertEquals(engine(outputs,false,RuntimeTraceObserver.NOOP).generate(request()).candidateFeatureValues(),
                    fused.generate(request()).candidateFeatureValues());
        }
        String shared = out("x","add(" + A + ",1)") + "," + out("y","mul(" + A + ",2)");
        assertFalse(engine(shared,true,RuntimeTraceObserver.NOOP).describePhysicalPlan().contains(RULE));
    }

    @Test public void namedBoundariesAndOfflineKeepOrdinaryExecution() {
        String config = out("s", A) + "," + out("x","mul(s,2)");
        assertFalse(engine(config,true,RuntimeTraceObserver.NOOP).describePhysicalPlan().contains(RULE));
        FeatureDagEngine offline = FeatureDagEngine.init(BASE + out("x","mul(" + A + ",2)") + "]}",
                InitOptions.builder().environment(ExecutionEnvironment.OFFLINE).fusionEnabled(true).build());
        assertFalse(offline.describePhysicalPlan().contains(RULE));
    }

    @Test public void zeroMissingAndInvalidIndicesDoNotFillATable() {
        List<Integer> empty = Collections.emptyList();
        OnlineGenerateRequest input = new OnlineGenerateRequest("r",data(3),Arrays.asList(
                row(empty, empty), row(null,empty), row(Arrays.asList(2,3),empty), row(Arrays.asList(-1),empty)));
        Probe p = new Probe();
        List<Map<String,List<?>>> rows = compare(out("x","mul(" + A + ",factor)"),input,p);
        assertEquals(empty,rows.get(0).get("x"));
        for (int i = 1; i < rows.size(); i++) assertEquals(Collections.singletonList(-99L),rows.get(i).get("x"));
        assertEquals(0,p.tables);
    }

    @Test public void deltaDoesNotSwapSequenceAndClock() {
        String output = out("x","to_bigint(calc_delta_seq(factor," + A + "))");
        FeatureDagEngine fused = engine(output,true,RuntimeTraceObserver.NOOP);
        assertFalse(fused.describePhysicalPlan().contains(RULE));
        assertEquals(engine(output,false,RuntimeTraceObserver.NOOP).generate(request()).candidateFeatureValues(),
                fused.generate(request()).candidateFeatureValues());
    }

    @Test public void emptyChecksAreLocalToEachGroupEvenWhenGroupsAreInterleavedWithHits() {
        String output = out("x","to_bigint(log_base(" + A + ",2,factor))");
        List<Integer> empty = Collections.emptyList();
        List<Map<String,List<?>>> rows = Arrays.asList(row(empty,empty), row(Arrays.asList(1),empty), row(empty,empty));
        OnlineBatchGenerateRequest input = new OnlineBatchGenerateRequest("batch",Arrays.asList(
                new OnlineRequestGroup("bad",data(0),rows), new OnlineRequestGroup("ok",data(10),rows)));
        Probe p = new Probe();
        List<GenerateResult> expected = engine(output,false,RuntimeTraceObserver.NOOP).generateBatch(input).groupResults();
        List<GenerateResult> actual = engine(output,true,p.observer).generateBatch(input).groupResults();
        for (int i = 0; i < 2; i++) {
            assertEquals(expected.get(i).candidateFeatureValues(),actual.get(i).candidateFeatureValues());
        }
        assertEquals(Collections.singletonList(-99L),actual.get(0).candidateFeatureValues().get(2).get("x"));
        assertEquals(empty,actual.get(1).candidateFeatureValues().get(2).get("x"));
        assertEquals(2,p.computed);
    }

    @Test public void differentDeltaOptionsAndCastsUseSeparateTables() {
        String expression = "to_bigint(to_int(calc_delta_seq(%s,factor,{\\\"divisor\\\":%d})))";
        for (int divisor : new int[] {2,4}) {
            Probe p = new Probe();
            compare(out("x",String.format(expression,A,2)) + "," + out("y",String.format(expression,B,divisor)),request(),p);
            assertEquals(divisor == 2 ? 3 : 6,p.computed);
        }
    }

    @Test public void emptyInputStillValidatesSharedArguments() {
        OnlineGenerateRequest input = new OnlineGenerateRequest("r",data(0),Collections.singletonList(
                row(Collections.<Integer>emptyList(),Collections.<Integer>emptyList())));
        Probe p = new Probe();
        assertEquals(Collections.singletonList(-99L),
                compare(out("x","to_bigint(log_base(" + A + ",2,factor))"),input,p).get(0).get("x"));
        assertEquals(0,p.tables);
    }

    @Test public void earlierStageWinsAndErrorLocationsFollowTheCurrentSelection() {
        String expr = "to_bigint(log_base(add(%s,1),2,100))";
        Map<String,List<?>> data = data(3);
        data.put("xs",Arrays.asList(-2L,3L,Long.MAX_VALUE));
        OnlineGenerateRequest input = new OnlineGenerateRequest("r",data,Arrays.asList(
                row(Arrays.asList(0,2),Arrays.asList(2,1)), row(Arrays.asList(1),Arrays.asList(1))));
        Probe p = new Probe();
        List<Map<String,List<?>>> rows = compare(out("x",String.format(expr,A)) + "," + out("y",String.format(expr,B)),input,p);
        assertEquals(Collections.singletonList(-99L),rows.get(0).get("x"));
        assertEquals(Collections.singletonList(2L),rows.get(1).get("x"));
        assertTrue(p.trace,p.trace.contains("add failed at sequence index 1"));
        assertTrue(p.trace,p.trace.contains("add failed at sequence index 0"));
        assertEquals(3,p.computed);
    }

    @Test public void identitiesAreLocalToTheGroupAndCall() {
        String expr = out("x","mul(" + A + ",factor)");
        Probe p = new Probe();
        FeatureDagEngine e = engine(expr,true,p.observer);
        List<GenerateResult> result = e.generateBatch(new OnlineBatchGenerateRequest("b",Arrays.asList(
                new OnlineRequestGroup("one",data(2),ROWS),new OnlineRequestGroup("two",data(5),ROWS)))).groupResults();
        assertEquals(Arrays.asList(10L,4L,10L),result.get(0).candidateFeatureValues().get(0).get("x"));
        assertEquals(Arrays.asList(25L,10L,25L),result.get(1).candidateFeatureValues().get(0).get("x"));
        assertEquals(6,p.computed);
        e.generate(request());
        e.generate(request());
        assertEquals(12,p.computed);
    }

    @Test public void sparseHistoryAndBorrowedColumnsAreSafe() {
        Map<String,List<?>> shared = data(3);
        List<Long> xs = new ArrayList<Long>(Collections.nCopies(10000,4L));
        shared.put("xs",xs);
        Map<String,List<?>> columns = Collections.<String,List<?>>singletonMap("a",
                Arrays.asList(Arrays.asList(9999,9999),Arrays.asList(0),null));
        OnlineColumnarGenerateRequest request = OnlineColumnarGenerateRequest.borrowed(
                "r",shared,Arrays.asList("A","B","C"),columns);
        String output = out("x","mul(" + A + ",factor)");
        Probe p = new Probe();
        Map<String,List<?>> result = engine(output,true,p.observer).generateColumnarResult(request).candidateFeatureColumns();
        assertEquals(engine(output,false,RuntimeTraceObserver.NOOP).generateColumnarResult(request).candidateFeatureColumns(),result);
        assertEquals(2,p.computed);
        xs.set(9999,42L);
        assertEquals(Arrays.asList(12L,12L),result.get("x").get(0));
    }

    /** 扩展只声明计算能力。不注册规则、执行器或缓存。计数仅供单测观察实际计算量。 */
    private static class Square implements OperatorDefinition {
        int evaluations;
        @Override public String name() { return "square"; }
        @Override public int minArguments() { return 1; }
        @Override public int maxArguments() { return 1; }
        @Override public boolean deterministic() { return true; }
        @Override public boolean sideEffectFree() { return true; }
        @Override public boolean supportsSequenceView() { return false; }
        @Override public ComputationGranularity granularity() { return ComputationGranularity.ELEMENT_WISE; }
        @Override public OperatorInference infer(List<OperatorInputMetadata> args) {
            return new OperatorInference(DataType.BIGINT,args.get(0).entityScopes(), ValueShape.SEQUENCE);
        }
        @Override public Object evaluate(List<Object> args) {
            Object value = args.get(0);
            if (!(value instanceof List<?>)) return square(value);
            List<Object> values = new ArrayList<Object>();
            for (Object element : (List<?>) value) values.add(square(element));
            return values;
        }
        private Object square(Object value) {
            evaluations++;
            long x = ((Number)value).longValue();
            return x == 2 ? null : Long.valueOf(x * x);
        }
    }

    @Test public void extensionComputesOncePerPositionIncludingNull() {
        String config = out("x","square(" + A + ")") + "," + out("y","square(" + B + ")");
        Square normal = new Square();
        Square fast = new Square();
        Probe p = new Probe();
        List<Map<String,List<?>>> plain = engine(config,false,RuntimeTraceObserver.NOOP,normal)
                .generate(request()).candidateFeatureValues();
        List<Map<String,List<?>>> fused = engine(config,true,p.observer,fast).generate(request()).candidateFeatureValues();
        assertEquals(plain,fused);
        assertEquals(Arrays.asList(25L,null,25L),fused.get(0).get("x"));
        assertEquals(10,normal.evaluations);
        assertEquals(3,fast.evaluations);
        assertEquals(3,p.computed);
    }

    @Test public void unsafeAndUndeclaredExtensionsStayGeneric() {
        for (Square extension : Arrays.asList(
                new Square() { @Override public boolean deterministic() { return false; } },
                new Square() { @Override public boolean sideEffectFree() { return false; } },
                new Square() { @Override public ComputationGranularity granularity() { return ComputationGranularity.GENERAL; } })) {
            FeatureDagEngine e = engine(out("x","square(" + A + ")"),true,RuntimeTraceObserver.NOOP,extension);
            assertFalse(e.describePhysicalPlan().contains(RULE));
        }
    }

    @Test public void concurrentCallsNeverShareArgumentsOrTables() throws Exception {
        String config = out("x","sub(factor,mul(" + A + ",3))");
        final FeatureDagEngine e = engine(config,true,RuntimeTraceObserver.NOOP);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<List<?>>> calls = new ArrayList<Callable<List<?>>>();
            for (int i = 0; i < 400; i++) {
                final int factor = i;
                calls.add(() -> e.generate(new OnlineGenerateRequest("same",data(factor),ROWS))
                        .candidateFeatureValues().get(0).get("x"));
            }
            List<Future<List<?>>> results = pool.invokeAll(calls);
            for (int i = 0; i < results.size(); i++) {
                assertEquals(Arrays.asList(i-15L,i-6L,i-15L), results.get(i).get());
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
