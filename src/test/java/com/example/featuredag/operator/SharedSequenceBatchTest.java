package com.example.featuredag.operator;

import com.example.featuredag.runtime.SequenceBlock;
import org.junit.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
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
        }, List.of(new ListBatchColumn(left), new ListBatchColumn(right)));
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
        for (String name : List.of("find_indices_any", "hit", "intersection")) {
            boolean events = name.equals("hit");
            CountingList source = new CountingList(IntStream.range(0, 300)
                    .mapToObj(i -> events ? Map.of("key", "k" + i) : "k" + i).toList());
            List<Object> left = new ArrayList<>(Collections.nCopies(16, source));
            left.set(0, List.of());
            var result = registry.evaluateBatch(name, call(left, Collections.nCopies(16, List.of("k77")), 8));
            assertEquals(events ? List.of(Map.of("key", "k77")) : name.equals("intersection")
                    ? List.of("k77") : List.of(77), result.values().valueAt(15));
            assertTrue(name + " reads " + source.reads, source.reads >= 600 && source.reads <= 615);
        }
    }

    @Test public void sharedRightIsReadOnceWithoutDestructiveRemoveAcrossRows() {
        CountingList right = new CountingList(IntStream.range(0, 500).boxed().toList());
        List<?> left = IntStream.range(0, 12).mapToObj(i -> List.of(12L, i, 12.0)).toList();
        var batch = registry.evaluateBatch("intersection", call(left, Collections.nCopies(12, right), 12));
        assertEquals(List.of(12L, 0), batch.values().valueAt(0));
        assertEquals(List.of(12L, 11), batch.values().valueAt(11));
        assertEquals(500, right.reads);
    }

    @Test public void orderedSelectionClearsPreviousMatchesAndHandlesNullsCollisionsAndDenseRows() {
        var history = new ArrayList<Object>();
        for (int i = 0; i < 500; i++) history.add(i % 3 == 0 ? null : i % 3 == 1 ? "Aa" : "BB");
        var queries = List.of(Arrays.asList("BB", "Aa", null, "BB"), List.of(), List.of("Aa"),
                "bad", Collections.singletonList(null), List.of("missing"), List.of("BB", "BB"));
        for (String name : List.of("find_indices_any", "intersection")) {
            var result = compare(name, Collections.nCopies(queries.size(), history), queries, queries.size());
            assertEquals(Set.of(3), result.rowFailures().keySet());
        }
    }

    @Test public void intersectionPreservesLeftCarrierPrecisionAndFailureOrderOnEitherSide() {
        var values = new ArrayList<Object>(Collections.nCopies(300, null));
        values.set(1, 9007199254740993L);
        values.set(2, -0.0);
        values.set(3, 1L);
        values.set(4, 1.0);
        var queries = List.of(List.of(1, 0, 9007199254740992D), List.of("1"), List.of(Double.NaN),
                Arrays.asList(1.0, null, 0), List.of(1, true), List.of(1L), List.of(0), List.of());
        var shared = Collections.nCopies(queries.size(), values);
        var batch = compare("intersection", shared, queries, 8);
        assertEquals(List.of(-0.0, 1L), batch.values().valueAt(0));
        compare("intersection", queries, shared, 8);
        compare("intersection", Collections.nCopies(8, Collections.nCopies(300, null)), queries, 8);
    }

    @Test public void hitValidatesAllEventsEvenWithEmptyKeysAndIsolatesEachViewAndFailure() {
        var items = IntStream.range(0, 500).mapToObj(i -> Map.of("key", "k" + i % 3, "n", i)).toList();
        var block = new SequenceBlock("events", 2L, items);
        var left = new ArrayList<Object>();
        for (var view : List.of(block.filterByColumn("key", "k1"), block.filterByColumn("key", "k2"), block)) {
            left.addAll(Collections.nCopies(8, view));
        }
        List<Object> bad = new ArrayList<>(items);
        bad.set(499, Map.of("n", 499));
        left.addAll(Collections.nCopies(8, bad));
        var right = new ArrayList<Object>();
        for (int i = 0; i < 4; i++) right.addAll(List.of(List.of("k1", "k2", "k1"), List.of("k2", 3),
                List.of("k1"), List.of(), List.of("k2"), List.of("k0"), "invalid", List.of("k1")));
        var result = compare("hit", left, right, 32);
        assertEquals(14, result.rowFailures().size());
        assertEquals(List.of(), result.values().valueAt(10));
    }

    @Test public void parallelCallsDoNotShareMutableSelections() throws Exception {
        try (var pool = Executors.newFixedThreadPool(6)) {
            var jobs = IntStream.range(0, 36).mapToObj(i -> pool.submit(() -> {
                var left = Collections.nCopies(10, Collections.nCopies(300, "k" + i));
                var right = Collections.nCopies(10, List.of("k" + i, "absent"));
                compare("intersection", left, right, 10);
                compare("find_indices_any", left, right, 10);
                compare("hit", Collections.nCopies(10, Collections.nCopies(300, Map.of("key", "k" + i))), right, 10);
            })).toList();
            for (var job : jobs) job.get();
        }
    }
}
