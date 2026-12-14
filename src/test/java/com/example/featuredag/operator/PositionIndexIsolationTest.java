package com.example.featuredag.operator;

import com.example.featuredag.operator.builtin.FindIndicesAnyOperator;
import com.example.featuredag.operator.builtin.FindIndicesOperator;
import com.example.featuredag.runtime.SequenceBlock;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class PositionIndexIsolationTest {
    private static BatchOperatorCall call(List<?> sequences, List<?> keys, int split) {
        return new BatchOperatorCall(new BatchLayout() {
            public int rowCount() { return keys.size(); }
            public BatchDomain domain() { return BatchDomain.ONLINE_CANDIDATE; }
            public int groupIndexAt(int i) { return i < split ? 0 : 1; }
            public int indexInGroupAt(int i) { return i < split ? i : i - split; }
        }, List.of(new ListBatchColumn(sequences), new ListBatchColumn(keys)));
    }

    @Test
    public void indexedRowsUseCompactSingletonsAndNeverExposeMutableLists() {
        var op = new FindIndicesOperator();
        var seq = Arrays.asList("a", null, "a");
        var values = op.evaluateBatch(call(Collections.nCopies(4, seq),
                Arrays.asList("b", null, "a", "a"), 4)).values();
        assertEquals(List.of(), values.valueAt(0));
        assertEquals(List.of(1), values.valueAt(1));
        assertEquals(List.of(0, 2), values.valueAt(2));
        assertSame(values.valueAt(2), values.valueAt(3));
        for (int i = 1; i <= 2; i++) {
            var indices = (List<?>) values.valueAt(i);
            assertThrows(UnsupportedOperationException.class, () -> indices.remove(0));
        }
    }

    @Test
    public void isolatesViewsGroupsAndFailureRows() {
        var op = new FindIndicesOperator();
        var a = Map.of("k", "A");
        var b = Map.of("k", "B");
        var block = new SequenceBlock("events", 1, List.of(b, a, b, a));
        var view = block.filterByColumn("k", "A");
        var sequences = List.of(block, block, view, view, view, 9, block, block, block, block);
        var batch = op.evaluateBatch(call(sequences, Collections.nCopies(sequences.size(), a), 7));
        assertEquals(List.of(5), List.copyOf(batch.rowFailures().keySet()));
        for (int i = 0; i < sequences.size(); i++) {
            if (i != 5) assertEquals(op.evaluate(List.of(sequences.get(i), a)), batch.values().valueAt(i));
        }
        assertNotSame(batch.values().valueAt(6), batch.values().valueAt(7));
        assertNotSame(batch.values().valueAt(6), batch.values().valueAt(8));
    }

    @Test
    public void anyPreservesSourceOrderAndIgnoresDuplicateTargets() {
        var op = new FindIndicesAnyOperator();
        var seq = new java.util.ArrayList<Integer>();
        for (int i = 0; i < 520; i++) seq.add(i + 3);
        seq.set(9, 1);
        seq.set(80, 2);
        seq.set(515, 1);
        var result = op.evaluateBatch(call(Collections.nCopies(5, seq),
                Collections.nCopies(5, List.of(2, 1, 2)), 5));
        assertFalse(result.hasFailures());
        for (int i = 0; i < 5; i++) assertEquals(List.of(9, 80, 515), result.values().valueAt(i));
    }
}
