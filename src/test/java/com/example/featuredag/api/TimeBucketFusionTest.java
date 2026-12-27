package com.example.featuredag.api;

import com.example.featuredag.operator.builtin.AddOperator;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.CacheKind;
import com.example.featuredag.runtime.RuntimeNodeState;
import com.example.featuredag.runtime.RuntimeTraceObserver;
import com.example.featuredag.runtime.RuntimeTracePrinter;
import org.junit.Test;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class TimeBucketFusionTest {
    private static final String A = "find_indices(tag,k)";
    private static final String B = "find_indices(pos,k)";
    private static final List<Map<String, List<?>>> ROWS = Arrays.<Map<String, List<?>>>asList(
            Collections.<String, List<?>>singletonMap("k", Collections.singletonList("A")),
            Collections.<String, List<?>>singletonMap("k", Collections.singletonList("B")),
            Collections.<String, List<?>>singletonMap("k", Collections.singletonList("A")));

    private static String base(String name, String type, String scope, String shape) {
        return "{\"name\":\"" + name + "\",\"definition_type\":\"BASE\",\"type\":\"" + type
                + "\",\"entity_scopes\":[\"" + scope + "\"],\"value_shape\":\"" + shape + "\"},";
    }

    private static String output(String name, String expression, int limit) {
        return "{\"name\":\"" + name + "\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\","
                + "\"value_shape\":\"SEQUENCE\",\"dft\":\"missing\",\"seq_max_length\":" + limit
                + ",\"expression\":\"" + expression + "\"}";
    }

    private static String zip(String indices, int logBase) {
        return "zip_concat(zip_concat(slice_by_indices(pos," + indices + "),slice_by_indices(tag," + indices
                + ")),to_bigint(log_base(add(calc_delta_seq(slice_by_indices(ts," + indices
                + "),clock),1)," + logBase + ",100)))";
    }

    private static FeatureDagEngine engine(String outputs, boolean fusion, RuntimeTraceObserver trace) {
        String config = "{\"feature_set_name\":\"buckets\",\"version\":\"1\",\"features\":["
                + base("tag","STRING","USER","SEQUENCE") + base("pos","STRING","USER","SEQUENCE")
                + base("ts","DOUBLE","USER","SEQUENCE") + base("clock","DOUBLE","SCENE","SCALAR")
                + base("k","STRING","ITEM","SCALAR") + outputs + "]}";
        return FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .propagateMissingInputs(true).fusionEnabled(fusion).runtimeTraceObserver(trace).build());
    }

    private static Map<String, List<?>> data(double clock, Double... ts) {
        Map<String, List<?>> map = new LinkedHashMap<String, List<?>>();
        map.put("tag", Arrays.asList("A","B","A"));
        map.put("pos", Arrays.asList("A","A","B"));
        map.put("ts", Arrays.asList(ts));
        map.put("clock", Collections.singletonList(clock));
        return map;
    }

    private static OnlineGenerateRequest request(Map<String, List<?>> shared) {
        return new OnlineGenerateRequest("same-id", shared, ROWS);
    }

    private static String two(int otherBase) {
        return output("x", zip(A, 2), 2) + "," + output("y", zip(B, otherBase), 2);
    }

    @Test public void differentFiltersSharePositionsOnlyWhenParametersAgree() {
        for (int base : new int[] {2, 4}) {
            int[] counts = new int[3];
            FeatureDagEngine e = engine(two(base), true, (id, plan, result) -> {
                for (RuntimeNodeState s : result.nodeStates().values()) {
                    if (!s.cacheStats().containsKey(CacheKind.TIME_BUCKET)) continue;
                    counts[0] += s.dedupInputCount();
                    counts[1] += s.uniqueInputCount();
                    if (s.cacheHit()) counts[2]++;
                }
            });
            assertTrue(e.describePhysicalPlan().contains("rewriteRuleId=sequence-time-bucket"));
            assertFalse(e.describePhysicalPlan().contains("terminalLimit="));
            OnlineGenerateRequest input = request(data(10, 7., 9., 3.));
            List<Map<String,List<?>>> rows = e.generate(input).candidateFeatureValues();
            assertEquals(engine(two(base), false, RuntimeTraceObserver.NOOP).generate(input).candidateFeatureValues(), rows);
            assertEquals(Arrays.asList("A#A#2","B#A#3"), rows.get(0).get("x"));
            assertArrayEquals(new int[] {10, base == 2 ? 3 : 6, base == 2 ? 1 : 0}, counts);
            if (base == 2) assertSame(rows.get(0).get("x").get(0), rows.get(0).get("y").get(0));
        }
    }

    @Test public void invalidTailFailsOnlyMatchingRowsEvenAfterOutputLimit() {
        String config = output("x", zip(A, 2), 1);
        FeatureDagEngine e = engine(config, true, RuntimeTraceObserver.NOOP);
        assertTrue(e.describePhysicalPlan().contains("terminalLimit=1, rewriteRuleId=sequence-zip"));
        for (Double[] ts : new Double[][] {{7.,9.,11.}, {7.,9.,Double.NaN}, {7.,9.}}) {
            OnlineGenerateRequest input = request(data(10, ts));
            List<Map<String,List<?>>> rows = e.generate(input).candidateFeatureValues();
            assertEquals(engine(config, false, RuntimeTraceObserver.NOOP).generate(input).candidateFeatureValues(), rows);
            assertEquals(Collections.singletonList("missing"), rows.get(0).get("x"));
            assertEquals(Collections.singletonList("A#B#1"), rows.get(1).get("x"));
            assertEquals(rows.get(0), rows.get(2));
        }
    }

    @Test public void sameExecutionIdAndDifferentGroupsDoNotShareValues() {
        FeatureDagEngine e = engine(two(2), true, RuntimeTraceObserver.NOOP);
        Map<String,List<?>> s1 = data(10, 7., 9., 3.);
        Map<String,List<?>> s2 = data(14, 7., 9., 3.);
        OnlineBatchGenerateRequest batch = new OnlineBatchGenerateRequest("batch", Arrays.asList(
                new OnlineRequestGroup("one",s1,ROWS), new OnlineRequestGroup("two",s2,ROWS)));
        List<GenerateResult> results = e.generateBatch(batch).groupResults();
        List<Map<String,List<?>>> a = e.generate(request(s1)).candidateFeatureValues();
        List<Map<String,List<?>>> b = e.generate(request(s2)).candidateFeatureValues();
        assertEquals("A#A#2", a.get(0).get("x").get(0));
        assertEquals("A#A#3", b.get(0).get("x").get(0));
        assertEquals(a, results.get(0).candidateFeatureValues());
        assertEquals(b, results.get(1).candidateFeatureValues());
    }

    @Test public void downstreamReadOfNamedZipStillSeesFullLength() {
        String config = output("x", zip(A, 2), 1)
                + ",{\"name\":\"n\",\"definition_type\":\"DERIVED\",\"type\":\"INT\","
                + "\"value_shape\":\"SCALAR\",\"dft\":-1,\"expression\":\"get_seq_length(x)\"}";
        FeatureDagEngine e = engine(config, true, RuntimeTraceObserver.NOOP);
        assertFalse(e.describePhysicalPlan().contains("terminalLimit="));
        Map<String, List<?>> row = e.generate(request(data(10,7.,9.,3.))).candidateFeatureValues().get(0);
        assertEquals(Collections.singletonList("A#A#2"), row.get("x"));
        assertEquals(Collections.singletonList(2), row.get("n"));
    }

    @Test public void sharedSubexpressionsAndInvalidConfigRemainOnOriginalPath() {
        String invalid = output("x", zip(A, 1), 1);
        assertFalse(engine(invalid,true,RuntimeTraceObserver.NOOP).describePhysicalPlan()
                .contains("rewriteRuleId=sequence-time-bucket"));
        String config = output("x", zip(A,2), 1) + "," + output("y", zip(A,4), 1);
        FeatureDagEngine e = engine(config,true,RuntimeTraceObserver.NOOP);
        assertFalse(e.describePhysicalPlan().contains("rewriteRuleId=sequence-time-bucket"));
        OnlineGenerateRequest r = request(data(10, 7.,9.,3.));
        assertEquals(engine(config,false,RuntimeTraceObserver.NOOP).generate(r).candidateFeatureValues(),
                e.generate(r).candidateFeatureValues());
    }

    @Test public void groupLimitPreservesLaterCountsAndDelimiterCollisions() {
        String config = output("x","group_count_concat(zip_concat(pos,tag))",1);
        FeatureDagEngine e = engine(config,true,RuntimeTraceObserver.NOOP);
        assertTrue(e.describePhysicalPlan().contains("terminalLimit=1, rewriteRuleId=group-count-zip"));
        Map<String,List<?>> values = data(10,7.,9.,3.);
        values.put("pos", Arrays.asList("P","Q","P"));
        assertEquals(Collections.singletonList("P#A#2"),e.generate(request(values)).featureValues().get("x"));
        values.put("pos", Arrays.asList("P#Q","R","P"));
        values.put("tag", Arrays.asList("A","B","Q#A"));
        assertEquals(Collections.singletonList("P#Q#A#2"),e.generate(request(values)).featureValues().get("x"));
    }

    @Test public void failurePriorityAndLocalIndexSurviveSharing() {
        StringBuilder trace = new StringBuilder();
        FeatureDagEngine e = engine(two(2), true, (id,plan,result) ->
                trace.append(RuntimeTracePrinter.print(id,plan,result)));
        // x 的 A 同时命中负对数真数和 NaN。先执行的 delta 应先报错，NaN 在 x 的第 2 位、y 的第 1 位。
        Map<String,List<?>> s = data(10,11.,9.,Double.NaN);
        s.put("pos", Arrays.asList("B","B","A"));
        OnlineGenerateRequest input = request(s);
        assertEquals(engine(two(2),false,RuntimeTraceObserver.NOOP).generate(input).candidateFeatureValues(),
                e.generate(input).candidateFeatureValues());
        assertTrue(trace.toString().contains("timeBucketPositions="));
        assertTrue(trace.toString().contains("timeBucketComputed="));
        assertTrue(trace.toString().contains("calc_delta_seq element at index 1 must be finite"));
        assertTrue(trace.toString().contains("calc_delta_seq element at index 0 must be finite"));
    }

    @Test public void sparseHistoryIgnoresUnmatchedInvalidTimes() {
        int length = 12000;
        Double[] times = new Double[length];
        Arrays.fill(times, Double.NaN);
        times[length - 1] = 7.;
        String[] keys = new String[length];
        Arrays.fill(keys, "other");
        keys[length - 1] = "A";
        Map<String,List<?>> values = data(10, times);
        values.put("pos", Arrays.asList(keys));
        values.put("tag", Arrays.asList(keys));
        OnlineGenerateRequest input = request(values);
        List<Map<String,List<?>>> rows = engine(two(2),true,RuntimeTraceObserver.NOOP)
                .generate(input).candidateFeatureValues();
        assertEquals(Collections.singletonList("A#A#2"), rows.get(0).get("x"));
        assertEquals(Collections.emptyList(), rows.get(1).get("x"));
        assertEquals(engine(two(2),false,RuntimeTraceObserver.NOOP).generate(input).candidateFeatureValues(), rows);
    }

    @Test public void doubleAndIntegerAdditionRetainsDecimalSemantics() {
        AddOperator op = new AddOperator();
        for (double x : new double[] {-0.0, 1.0, -5.0, .25, 0x1.0p52, 0x1.0p53, 1.0e20}) {
            for (long n : new long[] {0, 1, -1, 1L << 52, Long.MAX_VALUE, Long.MIN_VALUE}) {
                Double expected = BigDecimal.valueOf(x).add(BigDecimal.valueOf(n)).doubleValue();
                assertEquals(expected, op.evaluate(Arrays.<Object>asList(x, n)));
                assertEquals(expected, op.evaluate(Arrays.<Object>asList(n, x)));
            }
        }
        assertThrows(IllegalArgumentException.class, () -> op.evaluate(Arrays.<Object>asList(Double.NaN, 1)));
        assertThrows(IllegalArgumentException.class, () -> op.evaluate(Arrays.<Object>asList(Long.MAX_VALUE, 1L)));
    }
}
