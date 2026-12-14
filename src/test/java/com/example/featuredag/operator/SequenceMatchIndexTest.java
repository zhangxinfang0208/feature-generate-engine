package com.example.featuredag.operator;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Random;

import static org.junit.Assert.*;

public class SequenceMatchIndexTest {
    private record Collision(int value) {
        @Override public int hashCode() { return 7; }
    }

    @Test
    public void collisionsNullAndMixedKeysMatchLinearScan() {
        var values = new ArrayList<Object>(Arrays.asList(null, 1, "1", null));
        for (int i = 0; i < 256; i++) values.add(new Collision(i % 83));
        check(values, Arrays.asList(null, 1, "1", 1L, new Collision(0), new Collision(70), new Collision(-1)));
    }

    @Test
    public void emptySequenceDoesNotHashCandidates() {
        Object key = new Object() {
            @Override public int hashCode() { throw new IllegalArgumentException("unhashable"); }
        };
        assertEquals(List.of(), SequenceMatchIndex.positions(0, i -> null).positionsOf(key));
        for (SequenceMatchMode mode : SequenceMatchMode.values()) {
            assertEquals(0, SequenceMatchIndex.counts(List.of(), mode).count(key));
        }
    }

    @Test
    public void emptyRepeatedAndSparseInputsRetainOrderAndReadOnlyResults() {
        check(List.of(), List.of("x"));
        check(Collections.nCopies(10000, 1), List.of(1, 2));
        Random random = new Random(192);
        for (int n : new int[] {1, 3, 31, 300, 500, 1024, 17000}) {
            var values = new ArrayList<Integer>();
            for (int i = 0; i < n; i++) values.add(random.nextInt(n));
            check(values, List.of(-1, 0, n / 2, n - 1, values.getLast()));
        }
    }

    private static void check(List<?> sequence, List<?> keys) {
        var positions = SequenceMatchIndex.positions(sequence.size(), sequence::get);
        var counts = SequenceMatchIndex.counts(sequence, SequenceMatchMode.FREQUENCY);
        var hits = SequenceMatchIndex.counts(sequence, SequenceMatchMode.PRESENCE);
        for (Object key : keys) {
            var expected = new ArrayList<Integer>();
            for (int i = 0; i < sequence.size(); i++) {
                if (Objects.equals(sequence.get(i), key)) expected.add(i);
            }
            List<Integer> actual = positions.positionsOf(key);
            assertEquals(expected, actual);
            assertSame(actual, positions.positionsOf(key));
            assertThrows(UnsupportedOperationException.class, () -> actual.add(0));
            assertEquals(expected.size(), counts.count(key));
            assertEquals(expected.isEmpty() ? 0 : 1, hits.count(key));
        }
    }
}
