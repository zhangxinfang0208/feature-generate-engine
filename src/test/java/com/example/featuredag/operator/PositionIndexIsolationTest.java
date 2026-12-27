package com.example.featuredag.operator;

import com.example.featuredag.internal.Jdk8Compat;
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
        }, Jdk8Compat.<BatchColumn>listOf(new ListBatchColumn(sequences), new ListBatchColumn(keys)));
    }

    @Test
    public void indexedRowsUseCompactSingletonsAndNeverExposeMutableLists() {
        FindIndicesOperator op = new FindIndicesOperator();
        List<String> seq = Arrays.asList("a", null, "a");
        BatchColumn values = op.evaluateBatch(call(Collections.nCopies(4, seq),
                Arrays.asList("b", null, "a", "a"), 4)).values();
        assertEquals(Jdk8Compat.listOf(), values.valueAt(0));
        assertEquals(Jdk8Compat.listOf(1), values.valueAt(1));
        assertEquals(Jdk8Compat.listOf(0, 2), values.valueAt(2));
        assertSame(values.valueAt(2), values.valueAt(3));
        for (int i = 1; i <= 2; i++) {
            List<?> indices = (List<?>) values.valueAt(i);
            assertThrows(UnsupportedOperationException.class, () -> indices.remove(0));
        }
    }

    @Test
    public void isolatesViewsGroupsAndFailureRows() {
        FindIndicesOperator op = new FindIndicesOperator();
        Map<String, String> a = Jdk8Compat.mapOf("k", "A");
        Map<String, String> b = Jdk8Compat.mapOf("k", "B");
        SequenceBlock block = new SequenceBlock("events", 1, Jdk8Compat.listOf(b, a, b, a));
        OperatorSequence view = block.filterByColumn("k", "A");
        List<Object> sequences = Jdk8Compat.<Object>listOf(
                block, block, view, view, view, 9, block, block, block, block);
        BatchOperatorResult batch = op.evaluateBatch(call(sequences, Collections.nCopies(sequences.size(), a), 7));
        assertEquals(Jdk8Compat.listOf(5), Jdk8Compat.copyOfList(batch.rowFailures().keySet()));
        for (int i = 0; i < sequences.size(); i++) {
            if (i != 5) {
                assertEquals(op.evaluate(Jdk8Compat.<Object>listOf(sequences.get(i), a)), batch.values().valueAt(i));
            }
        }
        assertNotSame(batch.values().valueAt(6), batch.values().valueAt(7));
        assertNotSame(batch.values().valueAt(6), batch.values().valueAt(8));
    }

    @Test
    public void anyPreservesSourceOrderAndIgnoresDuplicateTargets() {
        FindIndicesAnyOperator op = new FindIndicesAnyOperator();
        List<Integer> seq = new java.util.ArrayList<Integer>();
        for (int i = 0; i < 520; i++) seq.add(i + 3);
        seq.set(9, 1);
        seq.set(80, 2);
        seq.set(515, 1);
        BatchOperatorResult result = op.evaluateBatch(call(Collections.nCopies(5, seq),
                Collections.nCopies(5, Jdk8Compat.listOf(2, 1, 2)), 5));
        assertFalse(result.hasFailures());
        for (int i = 0; i < 5; i++) assertEquals(Jdk8Compat.listOf(9, 80, 515), result.values().valueAt(i));
    }
}
