package com.example.featuredag.runtime;

import org.junit.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;

import static org.junit.Assert.*;

public class CandidateVectorOwnershipTest {
    @Test
    public void decodedColumnReusesTheValidatedCellsAndTheirMissingFlags() {
        var column = new DecodedCandidateColumn(3, i -> i == 1 ? null : List.of(i));
        var vector = new CandidateVectorValue(column);
        assertSame(column, vector.values());
        assertFalse(column.missingRows().contains(0));
        assertTrue(column.missingRows().contains(1));
        assertFalse(column.missingRows().contains(2));
        assertThrows(UnsupportedOperationException.class, () -> vector.values().set(0, "other"));
        assertSame(MissingRows.ALL, new DecodedCandidateColumn(3, i -> null).missingRows());
        assertNull(new DecodedCandidateColumn(0, i -> null).missingRows());
        assertNull(new DecodedCandidateColumn(3, i -> List.of()).missingRows());
    }

    @Test
    public void publicConstructorKeepsASnapshotOfExternalColumns() {
        List<Object> input = new ArrayList<>(Arrays.asList(List.of(1), null));
        var vector = new CandidateVectorValue(input);
        input.clear();
        assertEquals(Arrays.asList(List.of(1), null), vector.values());
        assertThrows(UnsupportedOperationException.class, vector.values()::clear);
    }

    @Test
    public void runtimeOwnedResultsDoNotReadEveryCandidateAgain() {
        class Results extends AbstractList<Object> implements RandomAccess {
            int reads;
            @Override public int size() { return 500; }
            @Override public Object get(int index) { reads++; return List.of(index); }
        }
        var results = new Results();
        var vector = CandidateVectorValue.owned(results);
        assertEquals(0, results.reads);
        assertEquals(List.of(99), vector.valueAt(99));
        assertEquals(1, results.reads);
        assertThrows(UnsupportedOperationException.class, () -> vector.values().set(0, null));
        assertThrows(UnsupportedOperationException.class, () -> vector.values().subList(1, 3).clear());
    }
}
