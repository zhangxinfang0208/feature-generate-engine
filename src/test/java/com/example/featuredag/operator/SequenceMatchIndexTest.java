package com.example.featuredag.operator;

import com.example.featuredag.internal.Jdk8Compat;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Random;

import static org.junit.Assert.*;

public class SequenceMatchIndexTest {
    private static final class Collision {
        private final int value;

        private Collision(int value) {
            this.value = value;
        }

        public int value() {
            return value;
        }

        @Override
        public boolean equals(Object other) {
            return this == other || (other instanceof Collision && value == ((Collision) other).value);
        }

        @Override
        public int hashCode() {
            return 7;
        }

        @Override
        public String toString() {
            return "Collision[value=" + value + "]";
        }
    }

    @Test
    public void collisionsNullAndMixedKeysMatchLinearScan() {
        List<Object> values = new ArrayList<Object>(Arrays.<Object>asList(null, 1, "1", null));
        for (int i = 0; i < 256; i++) values.add(new Collision(i % 83));
        check(values, Arrays.<Object>asList(null, 1, "1", 1L, new Collision(0), new Collision(70), new Collision(-1)));
    }

    @Test
    public void emptySequenceDoesNotHashCandidates() {
        Object key = new Object() {
            @Override public int hashCode() { throw new IllegalArgumentException("unhashable"); }
        };
        assertEquals(Jdk8Compat.listOf(), SequenceMatchIndex.positions(0, i -> null).positionsOf(key));
        for (SequenceMatchMode mode : SequenceMatchMode.values()) {
            assertEquals(0, SequenceMatchIndex.counts(Jdk8Compat.listOf(), mode).count(key));
        }
    }

    @Test
    public void emptyRepeatedAndSparseInputsRetainOrderAndReadOnlyResults() {
        check(Jdk8Compat.listOf(), Jdk8Compat.listOf("x"));
        check(Collections.nCopies(10000, 1), Jdk8Compat.listOf(1, 2));
        Random random = new Random(192);
        for (int n : new int[] {1, 3, 31, 300, 500, 1024, 17000}) {
            List<Integer> values = new ArrayList<Integer>();
            for (int i = 0; i < n; i++) values.add(random.nextInt(n));
            check(values, Jdk8Compat.listOf(-1, 0, n / 2, n - 1, Jdk8Compat.last(values)));
        }
    }

    private static void check(List<?> sequence, List<?> keys) {
        SequenceMatchIndex positions = SequenceMatchIndex.positions(sequence.size(), sequence::get);
        SequenceMatchIndex counts = SequenceMatchIndex.counts(sequence, SequenceMatchMode.FREQUENCY);
        SequenceMatchIndex hits = SequenceMatchIndex.counts(sequence, SequenceMatchMode.PRESENCE);
        for (Object key : keys) {
            List<Integer> expected = new ArrayList<Integer>();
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
