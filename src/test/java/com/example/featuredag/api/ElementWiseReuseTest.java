package com.example.featuredag.api;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.ArgumentRole;
import com.example.featuredag.operator.ComputationGranularity;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.builtin.AbstractElementWiseOperator;
import com.example.featuredag.operator.builtin.InitialBusinessOperators;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class ElementWiseReuseTest {
    private static final String A = "slice_by_indices(xs,a)";
    private static final String B = "slice_by_indices(xs,b)";
    private static final String RULE = "rewriteRuleId=sequence-element-wise";
    private static final String BASE = "{\"feature_set_name\":\"positions\",\"version\":\"1\",\"features\":["
            + base("xs", "USER", "SEQUENCE", "BIGINT") + base("ys", "USER", "SEQUENCE", "BIGINT")
            + base("factor", "SCENE", "SCALAR", "BIGINT") + base("item", "ITEM", "SCALAR", "BIGINT")
            + base("a", "ITEM", "SEQUENCE", "INT") + base("b", "ITEM", "SEQUENCE", "INT")
            + base("names", "USER", "SEQUENCE", "STRING")
            + base("local", "ITEM", "SEQUENCE", "BIGINT");
    private static final List<Map<String,List<?>>> ROWS = Arrays.<Map<String, List<?>>>asList(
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
        OnlineGenerateRequest input = new OnlineGenerateRequest("r",data(3),Arrays.<Map<String, List<?>>>asList(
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
        List<Map<String,List<?>>> rows = Arrays.<Map<String, List<?>>>asList(row(empty,empty), row(Arrays.asList(1),empty), row(empty,empty));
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
        OnlineGenerateRequest input = new OnlineGenerateRequest("r",data(0),Collections.<Map<String, List<?>>>singletonList(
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
        OnlineGenerateRequest input = new OnlineGenerateRequest("r",data,Arrays.<Map<String, List<?>>>asList(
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
                Arrays.<List<?>>asList(Arrays.asList(9999,9999),Arrays.asList(0),null));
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
        final AtomicInteger evaluations = new AtomicInteger();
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
            evaluations.incrementAndGet();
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
        assertEquals(10,normal.evaluations.get());
        assertEquals(3,fast.evaluations.get());
        assertEquals(3,p.computed);
    }

    @Test public void unsafeAndUndeclaredExtensionsStayGeneric() {
        for (Square extension : Arrays.<Square>asList(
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

    private static String stringOut(String name, String expression) {
        return out(name, expression).replace("\"BIGINT\"", "\"STRING\"").replace(":-99", ":\"missing\"");
    }

    @Test public void standardRegistrationAndRolesCoverTheCatalog() {
        OperatorRegistry registry = OperatorRegistry.standard();
        List<String> expected = Arrays.asList("add","sub","mul","div","to_bigint","to_int","log_base",
                "calc_delta_seq","lower","min","max","discrete","list_concat");
        List<OperatorDefinition> definitions = InitialBusinessOperators.definitions();
        // 校验实际标准注册表的声明，不固定总注册数。
        for (OperatorDefinition original : definitions) {
            OperatorDefinition op = registry.require(original.name());
            assertEquals(op.name(), expected.contains(op.name()),
                    op.granularity() == ComputationGranularity.ELEMENT_WISE);
        }
        for (String name : Arrays.asList("discrete","list_concat","calc_delta_seq")) {
            assertEquals(ArgumentRole.ELEMENT,registry.require(name).argumentRole(0));
            assertEquals(ArgumentRole.SHARED,registry.require(name).argumentRole(1));
        }
        assertEquals(ArgumentRole.SHARED,registry.require("log_base").argumentRole(2));
        assertEquals(ArgumentRole.ALIGNED_SEQUENCE,registry.require("zip_concat").argumentRole(1));
    }

    @Test public void extremaCanBroadcastAndReuseNonFirstSequencePorts() {
        String pattern = "max(3,min(4,%s,factor),1)";
        Probe p = new Probe();
        List<Map<String,List<?>>> rows = compare(out("x",String.format(pattern,A)) + ","
                + out("y",String.format(pattern,B)),request(),p);
        // min/max 保留胜出的数值载体，这里是 INT 字面量。
        assertEquals(Arrays.asList(4,3,4),rows.get(0).get("x"));
        assertEquals(Arrays.asList(3,3),rows.get(0).get("y"));
        assertEquals(10,p.visits);
        assertEquals(3,p.computed);
        assertEquals(1,p.tables);
    }

    @Test public void sharedBoundarySequenceIsNotZippedWithTheData() {
        String pattern = "to_bigint(discrete(%s,[2,3,4,5]))";
        Probe p = new Probe();
        List<Map<String,List<?>>> rows = compare(out("x",String.format(pattern,A)) + ","
                + out("y",String.format(pattern,B)),request(),p);
        assertEquals(Arrays.asList(4L,1L,4L),rows.get(0).get("x"));
        assertEquals(Arrays.asList(1L,2L),rows.get(0).get("y"));
        assertEquals(10,p.visits);
        assertEquals(3,p.computed);
        assertEquals(1,p.tables);
    }

    @Test public void sharedSuffixAndLowerComposeForColumnarAndRowInputs() {
        String pattern = "lower(list_concat(%s,names,{\\\"delimiter\\\":\\\"/\\\"}))";
        String config = stringOut("x",String.format(pattern,A)) + "," + stringOut("y",String.format(pattern,B));
        Map<String,List<?>> shared = data(10);
        shared.put("names",Arrays.asList("AbC","ignored"));
        Probe p = new Probe();
        List<Map<String,List<?>>> values = compare(config,new OnlineGenerateRequest("r",shared,ROWS),p);
        assertEquals(Arrays.asList("5/abc","2/abc","5/abc"),values.get(0).get("x"));
        assertEquals(Arrays.asList("2/abc","3/abc"),values.get(0).get("y"));
        assertEquals(3,p.computed);
        assertEquals(1,p.tables);
        Map<String,List<?>> columns = new LinkedHashMap<String,List<?>>();
        for (String key : Arrays.asList("a","b")) {
            columns.put(key,Arrays.<List<?>>asList(ROWS.get(0).get(key),ROWS.get(1).get(key),null));
        }
        OnlineColumnarGenerateRequest r = OnlineColumnarGenerateRequest.borrowed(
                "col",shared,Arrays.asList("A","B","C"),columns);
        Probe col = new Probe();
        Map<String,List<?>> actual = engine(config,true,col.observer).generateColumnarResult(r).candidateFeatureColumns();
        assertEquals(engine(config,false,RuntimeTraceObserver.NOOP).generateColumnarResult(r).candidateFeatureColumns(),actual);
        assertEquals(Collections.singletonList("missing"),actual.get("x").get(2));
        assertEquals(3,col.computed);
    }

    @Test public void differentSharedSlotsAndWholeSequenceParametersCannotCollide() {
        Probe p = new Probe();
        String outputs = out("x","to_bigint(discrete(" + A + ",xs))") + ","
                + out("y","to_bigint(discrete(" + B + ",ys))");
        List<Map<String,List<?>>> rows = compare(outputs,request(),p);
        assertEquals(Arrays.asList(3L,1L,3L),rows.get(0).get("x"));
        assertEquals(Arrays.asList(0L,0L),rows.get(0).get("y"));
        assertEquals(2,p.tables);
        assertEquals(6,p.computed);
    }

    @Test public void sharedSequenceMustBeStableAndExtraElementInputsStillRequireAlignment() {
        for (String expr : Arrays.asList("to_bigint(discrete(" + A + ",local))",
                "min(" + A + ",ys)", "max(" + A + ",local)", "to_bigint(discrete(" + A + ",b))")) {
            String config = out("x",expr);
            FeatureDagEngine fused = engine(config,true,RuntimeTraceObserver.NOOP);
            assertFalse(expr,fused.describePhysicalPlan().contains(RULE));
            assertEquals(engine(config,false,RuntimeTraceObserver.NOOP).generate(request()).candidateFeatureValues(),
                    fused.generate(request()).candidateFeatureValues());
        }
        assertFalse(engine(stringOut("x","list_concat(" + A + ",local)"),true,RuntimeTraceObserver.NOOP)
                .describePhysicalPlan().contains(RULE));
    }

    @Test public void invalidSharedSequenceAndEmptySlicesKeepTheirOwnDefaultsAcrossGroups() {
        List<Integer> empty = Collections.emptyList();
        List<Map<String,List<?>>> rows = Arrays.<Map<String, List<?>>>asList(row(empty,empty),row(Arrays.asList(0,1),empty),row(empty,empty));
        String config = out("x","to_bigint(discrete(" + A + ",ys))") + ","
                + stringOut("y","list_concat(" + B + ",names)");
        Map<String,List<?>> bad = data(1);
        bad.put("ys",Arrays.asList(5L,2L));
        bad.put("names",Collections.<Object>emptyList());
        Map<String,List<?>> good = data(1);
        good.put("names",Collections.singletonList("ok"));
        OnlineBatchGenerateRequest request = new OnlineBatchGenerateRequest("b",Arrays.asList(
                new OnlineRequestGroup("bad",bad,rows),new OnlineRequestGroup("ok",good,rows)));
        List<GenerateResult> plain = engine(config,false,RuntimeTraceObserver.NOOP).generateBatch(request).groupResults();
        List<GenerateResult> fused = engine(config,true,RuntimeTraceObserver.NOOP).generateBatch(request).groupResults();
        for (int i = 0; i < 2; i++) assertEquals(plain.get(i).candidateFeatureValues(),fused.get(i).candidateFeatureValues());
        for (Map<String,List<?>> r : fused.get(0).candidateFeatureValues()) {
            assertEquals(Collections.singletonList(-99L),r.get("x"));
            assertEquals(Collections.singletonList("missing"),r.get("y"));
        }
        assertEquals(Collections.emptyList(),fused.get(1).candidateFeatureValues().get(0).get("x"));
        assertEquals(Arrays.asList(0L,0L),fused.get(1).candidateFeatureValues().get(1).get("x"));
        assertEquals(Collections.emptyList(),fused.get(1).candidateFeatureValues().get(2).get("y"));
    }

    @Test public void latePreparationErrorDoesNotMaskEarlierElementFailure() {
        Map<String,List<?>> input = data(10);
        input.put("xs",Arrays.asList(2L,Long.MAX_VALUE,3L));
        Probe p = new Probe();
        String config = out("x","to_bigint(discrete(add(" + A + ",1),[2,1]))");
        compare(config,new OnlineGenerateRequest("err",input,Collections.<Map<String, List<?>>>singletonList(
                row(Arrays.asList(0,1),Collections.<Integer>emptyList()))),p);
        assertTrue(p.trace,p.trace.contains("add failed at sequence index 1"));
    }

    @Test public void logBaseKeepsEmptyAndVariableBaseSemantics() {
        String config = out("x","to_bigint(log_base(100," + A + ",100))");
        Probe p = new Probe();
        assertEquals(Arrays.asList(2L,6L,2L),compare(config,request(),p).get(0).get("x"));
        assertEquals(3,p.computed);
        List<Integer> empty = Collections.emptyList();
        OnlineGenerateRequest r = new OnlineGenerateRequest("r",data(10),
                Arrays.<Map<String, List<?>>>asList(row(empty,empty),row(Collections.singletonList(0),empty)));
        List<Map<String,List<?>>> values = compare(out("x","to_bigint(log_base(" + A + ",1,100))"),r,new Probe());
        assertEquals(empty,values.get(0).get("x"));
        assertEquals(Collections.singletonList(-99L),values.get(1).get("x"));
    }

    /** 计数器仅供单测断言绑定与运算次数。普通和融合路径没有各自的运算实现。 */
    private static final class Scale extends AbstractElementWiseOperator<Long> {
        int preparations;
        int evaluations;
        Scale() { super("scale",2); }

        @Override public ArgumentRole argumentRole(int argument) {
            return argument == 0 ? ArgumentRole.ELEMENT : ArgumentRole.SHARED;
        }

        @Override protected Long prepare(List<Object> args) {
            preparations++;
            return ((Number)args.get(1)).longValue();
        }

        @Override protected Object compute(List<Object> args, Long factor, int index) {
            evaluations++;
            return ((Number)args.get(0)).longValue() * factor;
        }
    }

    @Test public void templateBindsOncePerGroupAndNodeIncludingEmptyRows() {
        String config = out("x","scale(" + A + ",factor)");
        List<Integer> empty = Collections.emptyList();
        List<Map<String,List<?>>> rows = Arrays.<Map<String, List<?>>>asList(row(empty,empty),ROWS.get(0),ROWS.get(1),row(empty,empty));
        OnlineBatchGenerateRequest input = new OnlineBatchGenerateRequest("b",Arrays.asList(
                new OnlineRequestGroup("one",data(2),rows),new OnlineRequestGroup("two",data(5),rows)));
        Scale normal = new Scale();
        Scale fast = new Scale();
        Probe p = new Probe();
        List<GenerateResult> plain = engine(config,false,RuntimeTraceObserver.NOOP,normal).generateBatch(input).groupResults();
        FeatureDagEngine fused = engine(config,true,p.observer,fast);
        List<GenerateResult> actual = fused.generateBatch(input).groupResults();
        for (int i = 0; i < 2; i++) assertEquals(plain.get(i).candidateFeatureValues(),actual.get(i).candidateFeatureValues());
        assertEquals(2,fast.preparations);
        assertEquals(6,fast.evaluations);
        assertEquals(10,normal.evaluations);
        assertEquals(6,p.computed);
        fused.generate(request());
        assertEquals(3,fast.preparations);
        assertEquals(9,fast.evaluations);
    }

    @Test public void legacyExtensionPortRestrictionsStillApply() {
        Square extension = new Square() {
            @SuppressWarnings("deprecation")
            @Override public boolean supportsElementWiseInput(int argument) { return false; }
        };
        assertFalse(engine(out("x","square(" + A + ")"),true,RuntimeTraceObserver.NOOP,extension)
                .describePhysicalPlan().contains(RULE));
    }
}
