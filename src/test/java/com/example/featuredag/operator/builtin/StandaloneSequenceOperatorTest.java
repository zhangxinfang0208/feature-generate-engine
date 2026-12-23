package com.example.featuredag.operator.builtin;

import com.example.featuredag.operator.BatchDomain;
import com.example.featuredag.operator.BatchLayout;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.ListBatchColumn;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.SequenceList;
import org.junit.Test;

import java.math.BigDecimal;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class StandaloneSequenceOperatorTest {
    private final AddOperator add = new AddOperator();
    private final LogBaseOperator log = new LogBaseOperator();
    private final ToBigintOperator cast = new ToBigintOperator();
    private final ZipConcatOperator zip = new ZipConcatOperator();

    private static List<Object> args(Object... values) { return Arrays.asList(values); }

    /** 普通 get 一旦被调用，立即暴露中间列退回逐元素装箱的问题。 */
    private static final class PrimitiveInput extends AbstractList<Double> implements DoubleSequence {
        private final double[] data;
        PrimitiveInput(double... data) { this.data = data; }
        @Override public int size() { return data.length; }
        @Override public double doubleAt(int i) { return data[i]; }
        @Override public Double get(int i) { throw new AssertionError("unexpected boxed read"); }
    }

    @Test public void independentKernelsKeepPrimitiveStorageAndImmutableSnapshots() {
        List<Double> history = Arrays.asList(10.0, 9.1, 7.0);
        Object delta = new CalculateDeltaSequenceOperator().evaluate(args(history, 10, Collections.singletonMap("need_ceil", 1)));
        history.set(0, -100.0);
        assertTrue(delta instanceof DoubleSequence);
        Object sum = add.evaluate(args(delta, 1));
        assertTrue(sum instanceof DoubleSequence);
        assertEquals(Arrays.asList(1.0, 2.0, 4.0), sum);
        Object logs = log.evaluate(args(sum, 2, 100));
        assertTrue(logs instanceof DoubleSequence);
        Object buckets = cast.evaluate(args(logs));
        assertTrue(buckets instanceof NumericSequences.Longs);
        assertEquals(Arrays.asList(0L, 1L, 2L), buckets);
        assertEquals(Arrays.asList("A#0", "B#1", "C#2"), zip.evaluate(args(Arrays.asList("A", "B", "C"), buckets)));
        for (Object result : args(delta, sum, logs, buckets)) {
            assertThrows(UnsupportedOperationException.class, () -> ((List<?>) result).set(0, null));
        }
    }

    @Test public void broadcastBothDirectionsMatchesDecimalOracleAcrossExactnessBoundary() {
        double[] values = {-0.0, 0.0, 0.1, -1.9, 0x1.0p52, -0x1.0p52, Math.nextUp(0x1.0p52),
                1.0000000000000002, 1e20, -1e20, Double.MIN_VALUE};
        PrimitiveInput input = new PrimitiveInput(values);
        for (Number offset : Arrays.<Number>asList(0, 1, 1.0, -2L, 1L << 52)) {
            List<Double> expected = new ArrayList<Double>();
            for (double x : values) {
                expected.add(BigDecimal.valueOf(x).add(BigDecimal.valueOf(offset.longValue())).doubleValue());
            }
            assertEquals(expected, add.evaluate(args(input, offset)));
            assertEquals(expected, add.evaluate(args(offset, input)));
        }
        assertEquals(Double.valueOf(0.3), add.evaluate(args(0.1, 0.2)));
        assertEquals(Arrays.asList(0.3), add.evaluate(args(Arrays.asList(0.1), 0.2)));
        assertEquals(Arrays.asList(0.0), add.evaluate(args(new PrimitiveInput(-0.0), -0.0)));
    }

    @Test public void logAndCastReadPrimitivesWithoutChangingValidationOrder() {
        assertEquals(Arrays.asList(0.0, 1.0, 2.0), log.evaluate(args(new PrimitiveInput(1, 2, 20), 2, 4)));
        assertEquals(Collections.emptyList(), log.evaluate(args(new PrimitiveInput(), 1, 10)));
        assertEquals("log_base failed at sequence index 0: log_base value must be finite",
                failure(log, args(new PrimitiveInput(Double.NaN), 1, 10)));
        assertEquals(failure(log, args(Arrays.asList(1.0, -2.0), 2, 10)),
                failure(log, args(new PrimitiveInput(1.0, -2.0), 2, 10)));
        assertEquals(failure(add, args(Arrays.asList(0.0, Double.POSITIVE_INFINITY), 1)),
                failure(add, args(new PrimitiveInput(0, Double.POSITIVE_INFINITY), 1)));
        for (double x : new double[] {Double.NaN, Double.POSITIVE_INFINITY, 0x1.0p63, -0x1.0p63}) {
            assertEquals(failure(cast, args(Arrays.asList(0.0, x))), failure(cast, args(new PrimitiveInput(0, x))));
        }
        double large = Math.nextDown(0x1.0p63);
        assertEquals(Arrays.asList(-1L, 2L, BigDecimal.valueOf(large).longValueExact()),
                cast.evaluate(args(new PrimitiveInput(-1.8, 2.1, large))));
    }

    private static String failure(AbstractBuiltinOperator op, List<Object> arguments) {
        return assertThrows(IllegalArgumentException.class, () -> op.evaluate(arguments)).getMessage();
    }

    @Test public void orderedPositionsOnlyUseMergeForProvenInputs() {
        FindIndicesOperator find = new FindIndicesOperator();
        IntersectionOperator intersection = new IntersectionOperator();
        List<Object> data = new ArrayList<Object>();
        for (int i = 0; i < 1000; i++) data.add(i % 2 == 0 ? null : "odd");
        Object even = find.evaluate(args(data, null));
        Object all = find.evaluate(args(Collections.nCopies(1000, "x"), "x"));
        assertTrue(even instanceof SequenceList.Positions);
        Object result = intersection.evaluate(args(all, even));
        assertTrue(result instanceof SequenceList.Positions);
        assertEquals(even, result);
        assertEquals(998, ((SequenceList.Positions) result).positionAt(499));
        assertEquals(Arrays.asList(4.0, 2L), intersection.evaluate(args(Arrays.asList(4.0, 2L, 4, 3), even)));
        assertEquals(Arrays.asList(2, 4), intersection.evaluate(args(even, Arrays.asList(4L, 2.0, 4))));
        assertThrows(IllegalArgumentException.class,
                () -> new SliceByIndicesOperator().evaluate(args(SequenceList.copyOf(data.subList(0, 900)), result)));
    }

    @Test public void twoColumnZipAcceptsBorrowedSlicesAndPreservesLongText() {
        List<String> source = Arrays.asList("a", "b");
        Object slice = new SliceByIndicesOperator().evaluate(args(SequenceList.borrowed(source), Arrays.asList(1, 0, 1)));
        Object longs = cast.evaluate(args(new PrimitiveInput(-1, 0, 9321)));
        Object actual = zip.evaluate(args(slice, longs, Collections.singletonMap("delimiter", "::")));
        assertEquals(Arrays.asList("-1#b#-1", "0#a#0", "9321#b#9321"), zip.evaluate(args(longs, slice, longs)));
        source.set(0, "changed");
        assertEquals(Arrays.asList("b::-1", "a::0", "b::9321"), actual);
        assertThrows(IllegalArgumentException.class, () -> zip.evaluate(args(slice, Arrays.asList(1, 2))));
    }

    @Test public void genericTemplateHonorsExternalViewAndSequenceArgumentOrder() {
        class View extends AbstractList<Object> implements OperatorSequence {
            @Override public Object get(int i) { throw new AssertionError("wrong access protocol"); }
            @Override public int size() { return 2; }
            @Override public Object elementAt(int i) { return i + 1; }
            @Override public OperatorSequence filterByColumn(String key, Object value) { throw new UnsupportedOperationException(); }
        }
        View v = new View();
        assertEquals(Arrays.asList(2L, 4L), add.evaluate(args(v, v)));
        assertEquals(Arrays.asList(2L, 3L), add.evaluate(args(1, v)));
        assertEquals(Arrays.asList(3, 4), new MaxOperator().evaluate(args(0, v, Arrays.asList(3, 4))));
        assertEquals(Arrays.asList("1#1", "2#2"), zip.evaluate(args(v, v)));
        assertThrows(IllegalArgumentException.class, () -> add.evaluate(args(v, Collections.singletonList(1))));
    }

    private static BatchOperatorCall batch(final int groupSize, List<?>... columns) {
        return new BatchOperatorCall(new BatchLayout() {
            public BatchDomain domain() { return BatchDomain.ONLINE_CANDIDATE; }
            public int rowCount() { return columns[0].size(); }
            public int groupIndexAt(int row) { return row / groupSize; }
            public int indexInGroupAt(int row) { return row % groupSize; }
        }, Arrays.stream(columns).map(ListBatchColumn::new).collect(java.util.stream.Collectors.toList()));
    }

    @Test public void batchConfigurationIsBoundOncePerGroupAndNeverPoisonsFollowingRows() {
        class CountingConfig extends HashMap<String, Object> {
            int reads;
            @Override public Set<String> keySet() { reads++; return super.keySet(); }
        }
        CountingConfig config = new CountingConfig();
        config.put("divisor", 2);
        Map<String, Integer> bad = Collections.singletonMap("divisor", 0);
        BatchOperatorCall call = batch(3, Collections.nCopies(6, Arrays.asList(2.0, 0.0)),
                Collections.nCopies(6, 10), args(config, bad, config, config, config, Collections.singletonMap("divisor", 1)));
        BatchOperatorResult result = new CalculateDeltaSequenceOperator().evaluateBatch(call);
        assertEquals(2, config.reads);
        assertEquals(Collections.singleton(1), result.rowFailures().keySet());
        assertEquals(Arrays.asList(4.0, 5.0), result.values().valueAt(2));
        assertEquals(Arrays.asList(8.0, 10.0), result.values().valueAt(5));
    }

    @Test public void adjacentLookupsScanOncePerGroupAndKeepLogicalPositions() {
        class Counted extends AbstractList<String> {
            int reads;
            @Override public int size() { return 4; }
            @Override public String get(int i) { reads++; return i % 2 == 0 ? "A" : "B"; }
        }
        Counted source = new Counted();
        BatchOperatorResult result = new FindIndicesOperator().evaluateBatch(batch(2,
                Collections.nCopies(4, source), args("A", "B", "B", "other")));
        assertFalse(result.hasFailures());
        assertEquals(2 * source.size(), source.reads);
        assertEquals(Arrays.asList(0, 2), result.values().valueAt(0));
        assertEquals(Arrays.asList(1, 3), result.values().valueAt(1));
        assertEquals(Arrays.asList(1, 3), result.values().valueAt(2));
        assertEquals(Collections.emptyList(), result.values().valueAt(3));
    }

    @Test public void speculativeIndexNeverHashesAnExternalElementOnFirstLookup() {
        Object external = new Object() {
            @Override public int hashCode() { throw new IllegalArgumentException("unhashable"); }
        };
        List<Object> sequence = args("A", external, "A");
        BatchOperatorResult result = new FindIndicesOperator().evaluateBatch(batch(2,
                Collections.nCopies(2, sequence), args("A", "A")));
        assertEquals(Arrays.asList(0, 2), result.values().valueAt(0));
        assertEquals(Collections.singleton(1), result.rowFailures().keySet());
    }

    @Test public void nativeCastAndOrderedIntersectionRemainRowLocalInBatch() {
        BatchOperatorResult result = cast.evaluateBatch(batch(3, args(new PrimitiveInput(2.9),
                new PrimitiveInput(2, Double.NaN), new PrimitiveInput(-1.9))));
        assertEquals(Collections.singleton(1), result.rowFailures().keySet());
        assertEquals(Collections.singletonList(-1L), result.values().valueAt(2));
        Object a = SequenceList.Positions.matching(300, i -> i % 3 == 0);
        Object b = SequenceList.Positions.matching(300, i -> i % 5 == 0);
        BatchOperatorResult matches = new IntersectionOperator().evaluateBatch(batch(2,
                args(a, Arrays.asList(5L, 0L), b), args(b, b, a)));
        assertFalse(matches.hasFailures());
        assertTrue(matches.values().valueAt(0) instanceof SequenceList.Positions);
        assertEquals(matches.values().valueAt(0), matches.values().valueAt(2));
        assertEquals(Arrays.asList(5L, 0L), matches.values().valueAt(1));
    }
}
