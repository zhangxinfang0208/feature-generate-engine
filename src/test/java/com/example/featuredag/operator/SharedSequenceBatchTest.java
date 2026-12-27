package com.example.featuredag.operator;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.runtime.SequenceBlock;
import org.junit.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.Assert.*;

public class SharedSequenceBatchTest {
    private final OperatorRegistry registry = OperatorRegistry.standard();

    private static class CountingList extends AbstractList<Object> {
        final List<?> data;
        int reads;
        CountingList(List<?> data) { this.data = data; }
        public Object get(int i) { reads++; return data.get(i); }
        public int size() { return data.size(); }
    }

    private static BatchOperatorCall call(List<?> left, List<?> right, int groupSize) {
        return new BatchOperatorCall(new BatchLayout() {
            public BatchDomain domain() { return BatchDomain.ONLINE_CANDIDATE; }
            public int rowCount() { return left.size(); }
            public int groupIndexAt(int i) { return i / groupSize; }
            public int indexInGroupAt(int i) { return i % groupSize; }
        }, Jdk8Compat.<BatchColumn>listOf(new ListBatchColumn(left), new ListBatchColumn(right)));
    }

    private BatchOperatorResult compare(String name, List<?> left, List<?> right, int groupSize) {
        BatchOperatorResult actual = registry.evaluateBatchRecovering(name, call(left, right, groupSize));
        for (int i = 0; i < left.size(); i++) {
            Object expected;
            try {
                expected = registry.evaluate(name, Arrays.asList(left.get(i), right.get(i)));
            } catch (RuntimeException e) {
                assertNull(actual.values().valueAt(i));
                assertNotNull(actual.rowFailures().get(i));
                assertEquals(e.getClass(), actual.rowFailures().get(i).getClass());
                assertEquals(e.getMessage(), actual.rowFailures().get(i).getMessage());
                continue;
            }
            assertFalse(actual.rowFailures().containsKey(i));
            assertEquals(name + " row " + i, expected, actual.values().valueAt(i));
            List<?> values = (List<?>) actual.values().valueAt(i);
            if (!values.isEmpty()) assertThrows(UnsupportedOperationException.class, () -> values.remove(0));
        }
        return actual;
    }

    @Test public void indexesOnlyRepeatedSourcesInEachGroupEvenAfterAnIndependentFirstRow() {
        for (String name : Jdk8Compat.listOf("find_indices_any", "hit", "intersection")) {
            final boolean events = name.equals("hit");
            CountingList source = new CountingList(Jdk8Compat.<Object>toList(IntStream.range(0, 300)
                    .mapToObj(i -> events ? (Object) Jdk8Compat.mapOf("key", "k" + i) : "k" + i)));
            List<Object> left = new ArrayList<Object>(Collections.<Object>nCopies(16, source));
            left.set(0, Jdk8Compat.listOf());
            BatchOperatorResult result = registry.evaluateBatch(
                    name, call(left, Collections.nCopies(16, Jdk8Compat.listOf("k77")), 8));
            assertEquals(events ? Jdk8Compat.<Object>listOf(Jdk8Compat.mapOf("key", "k77")) : name.equals("intersection")
                    ? Jdk8Compat.<Object>listOf("k77") : Jdk8Compat.<Object>listOf(77), result.values().valueAt(15));
            assertTrue(name + " reads " + source.reads, source.reads >= 600 && source.reads <= 615);
        }
    }

    @Test public void sharedRightIsReadOnceWithoutDestructiveRemoveAcrossRows() {
        CountingList right = new CountingList(Jdk8Compat.<Integer>toList(IntStream.range(0, 500).boxed()));
        List<?> left = Jdk8Compat.<List<Object>>toList(
                IntStream.range(0, 12).mapToObj(i -> Jdk8Compat.<Object>listOf(12L, i, 12.0)));
        BatchOperatorResult batch = registry.evaluateBatch("intersection", call(left, Collections.nCopies(12, right), 12));
        assertEquals(Jdk8Compat.<Object>listOf(12L, 0), batch.values().valueAt(0));
        assertEquals(Jdk8Compat.<Object>listOf(12L, 11), batch.values().valueAt(11));
        assertEquals(500, right.reads);
    }

    @Test public void orderedSelectionClearsPreviousMatchesAndHandlesNullsCollisionsAndDenseRows() {
        List<Object> history = new ArrayList<Object>();
        for (int i = 0; i < 500; i++) history.add(i % 3 == 0 ? null : i % 3 == 1 ? "Aa" : "BB");
        List<Object> queries = Jdk8Compat.<Object>listOf(Arrays.asList("BB", "Aa", null, "BB"), Jdk8Compat.listOf(),
                Jdk8Compat.listOf("Aa"), "bad", Collections.singletonList(null), Jdk8Compat.listOf("missing"),
                Jdk8Compat.listOf("BB", "BB"));
        for (String name : Jdk8Compat.listOf("find_indices_any", "intersection")) {
            BatchOperatorResult result = compare(name, Collections.nCopies(queries.size(), history), queries, queries.size());
            assertEquals(Jdk8Compat.setOf(3), result.rowFailures().keySet());
        }
    }

    @Test public void intersectionPreservesLeftCarrierPrecisionAndFailureOrderOnEitherSide() {
        List<Object> values = new ArrayList<Object>(Collections.<Object>nCopies(300, null));
        values.set(1, 9007199254740993L);
        values.set(2, -0.0);
        values.set(3, 1L);
        values.set(4, 1.0);
        List<Object> queries = Jdk8Compat.<Object>listOf(
                Jdk8Compat.<Object>listOf(1, 0, 9007199254740992D), Jdk8Compat.listOf("1"),
                Jdk8Compat.listOf(Double.NaN), Arrays.<Object>asList(1.0, null, 0),
                Jdk8Compat.<Object>listOf(1, true), Jdk8Compat.listOf(1L),
                Jdk8Compat.listOf(0), Jdk8Compat.listOf());
        List<List<Object>> shared = Collections.nCopies(queries.size(), values);
        BatchOperatorResult batch = compare("intersection", shared, queries, 8);
        assertEquals(Jdk8Compat.<Object>listOf(-0.0, 1L), batch.values().valueAt(0));
        compare("intersection", queries, shared, 8);
        compare("intersection", Collections.nCopies(8, Collections.nCopies(300, null)), queries, 8);
    }

    @Test public void hitValidatesAllEventsEvenWithEmptyKeysAndIsolatesEachViewAndFailure() {
        List<Map<String, Object>> items = Jdk8Compat.<Map<String, Object>>toList(
                IntStream.range(0, 500).mapToObj(i -> Jdk8Compat.<String, Object>mapOf("key", "k" + i % 3, "n", i)));
        SequenceBlock block = new SequenceBlock("events", 2L, items);
        List<Object> left = new ArrayList<Object>();
        for (OperatorSequence view : Jdk8Compat.<OperatorSequence>listOf(
                block.filterByColumn("key", "k1"), block.filterByColumn("key", "k2"), block)) {
            left.addAll(Collections.nCopies(8, view));
        }
        List<Object> bad = new ArrayList<Object>(items);
        bad.set(499, Jdk8Compat.<String, Object>mapOf("n", 499));
        left.addAll(Collections.nCopies(8, bad));
        List<Object> right = new ArrayList<Object>();
        for (int i = 0; i < 4; i++) {
            right.addAll(Jdk8Compat.<Object>listOf(
                    Jdk8Compat.listOf("k1", "k2", "k1"), Jdk8Compat.<Object>listOf("k2", 3),
                    Jdk8Compat.listOf("k1"), Jdk8Compat.listOf(), Jdk8Compat.listOf("k2"),
                    Jdk8Compat.listOf("k0"), "invalid", Jdk8Compat.listOf("k1")));
        }
        BatchOperatorResult result = compare("hit", left, right, 32);
        assertEquals(14, result.rowFailures().size());
        assertEquals(Jdk8Compat.listOf(), result.values().valueAt(10));
    }

    @Test public void parallelCallsDoNotShareMutableSelections() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<Future<?>> jobs = new ArrayList<Future<?>>(36);
            for (int idx = 0; idx < 36; idx++) {
                final int i = idx;
                jobs.add(pool.submit(() -> {
                    List<List<String>> left = Collections.nCopies(10, Collections.nCopies(300, "k" + i));
                    List<List<String>> right = Collections.nCopies(10, Jdk8Compat.listOf("k" + i, "absent"));
                    compare("intersection", left, right, 10);
                    compare("find_indices_any", left, right, 10);
                    compare("hit", Collections.nCopies(10, Collections.nCopies(300, Jdk8Compat.mapOf("key", "k" + i))),
                            right, 10);
                }));
            }
            for (Future<?> job : jobs) job.get();
        } finally {
            pool.shutdown();
            try {
                if (!pool.awaitTermination(30, TimeUnit.SECONDS)) {
                    pool.shutdownNow();
                }
            } catch (InterruptedException e) {
                pool.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }
}
