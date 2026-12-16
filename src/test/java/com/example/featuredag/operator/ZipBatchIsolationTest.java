package com.example.featuredag.operator;

import com.example.featuredag.operator.builtin.CalculateDeltaSequenceOperator;
import com.example.featuredag.operator.builtin.ZipConcatOperator;
import com.example.featuredag.runtime.ExternalValueMaterializer;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public final class ZipBatchIsolationTest {
    private final ZipConcatOperator zip = new ZipConcatOperator();

    @Test
    public void preservesGroupAndSequenceIdentitiesAcrossReusedRowsAndFailures() {
        List<String> a = Arrays.asList("s", "A", "e");
        List<String> b = Arrays.asList("s", "B", "e");
        List<Integer> ids = Arrays.asList(1, 2, 3);
        BatchOperatorResult r = evaluate(5,
                Arrays.asList(a, b, a, a, a, a),
                Arrays.asList(ids, ids, Collections.singletonList(1), ids, ids, ids),
                Arrays.asList(config("#"), config("#"), config("#"), config("|"), config("#"), config("#")));
        assertEquals(Collections.singleton(2), r.rowFailures().keySet());
        assertNull(r.values().valueAt(2));
        assertEquals(Arrays.asList("s#1", "A#2", "e#3"), r.values().valueAt(0));
        assertEquals(Arrays.asList("s#1", "B#2", "e#3"), r.values().valueAt(1));
        assertEquals(Arrays.asList("s|1", "A|2", "e|3"), r.values().valueAt(3));
        assertSame(r.values().valueAt(0), r.values().valueAt(4));
        assertNotSame(r.values().valueAt(0), r.values().valueAt(5));
        assertEquals(r.values().valueAt(0), r.values().valueAt(5));
    }

    @Test
    public void cacheFreezesAllColumnsIncludingTheTailOfWideRows() {
        List<Integer> a = Collections.singletonList(1);
        List<Integer> b = Collections.singletonList(2);
        BatchOperatorResult r = evaluate(4, Collections.nCopies(4, a), Collections.nCopies(4, b),
                Arrays.asList(a, b, a, a), Arrays.asList(b, b, a, b));
        assertFalse(r.hasFailures());
        assertEquals(Collections.singletonList("1#2#1#2"), r.values().valueAt(0));
        assertEquals(Collections.singletonList("1#2#2#2"), r.values().valueAt(1));
        assertEquals(Collections.singletonList("1#2#1#1"), r.values().valueAt(2));
        assertSame(r.values().valueAt(0), r.values().valueAt(3));
    }

    @Test
    public void deltaColumnPreservesNullAndMixedPrefixesAndRejectsEventsPerRow() {
        Object delta = new CalculateDeltaSequenceOperator().evaluate(
                Arrays.<Object>asList(Arrays.asList(1.0, 2.5, 12.0), 10.0));
        List<?> good = Arrays.asList(null, 42L, "A");
        List<?> bad = Arrays.asList(null, Collections.emptyMap(), "A");
        BatchOperatorResult r = evaluate(3, Arrays.asList(good, bad, good), Collections.nCopies(3, delta));
        assertEquals(Arrays.asList("null#9.0", "42#7.5", "A#-2.0"), r.values().valueAt(0));
        assertEquals(Collections.singleton(1), r.rowFailures().keySet());
        assertTrue(r.rowFailures().get(1).getMessage().contains("column 0, row 1"));
        assertSame(r.values().valueAt(0), r.values().valueAt(2));
    }

    @Test
    public void onlyCompleteOwnedStringsCanBypassRecursiveOutputCopy() {
        List<String> left = Arrays.asList("left", "right");
        List<?> output = (List<?>) zip.evaluate(Arrays.<Object>asList(left, Arrays.asList(1.0, -0.0)));
        ExternalValueMaterializer materializer = new ExternalValueMaterializer();
        assertSame(output, materializer.materializeRaw(output));
        assertSame(output, materializer.materializeRaw(output, 2));
        assertThrows(UnsupportedOperationException.class, output::clear);
        assertThrows(UnsupportedOperationException.class, () -> output.set(0, null));
        Object prefix = materializer.materializeRaw(output, 1);
        assertEquals(Collections.singletonList("left#1.0"), prefix);
        assertNotSame(output, prefix);
        Object external = materializer.materializeRaw(Collections.singletonList(left));
        left.set(0, "changed");
        assertEquals(Arrays.asList("left#1.0", "right#-0.0"), output);
        assertEquals(Collections.singletonList(Arrays.asList("left", "right")), external);
        assertEquals(Collections.emptyList(), materializer.materializeRaw(output, 0));
    }

    private static Map<String, String> config(String delimiter) {
        return Collections.singletonMap("delimiter", delimiter);
    }

    private BatchOperatorResult evaluate(final int perGroup, List<?>... data) {
        final int size = data[0].size();
        BatchLayout layout = new BatchLayout() {
            @Override public BatchDomain domain() { return BatchDomain.ONLINE_CANDIDATE; }
            @Override public int rowCount() { return size; }
            @Override public int groupIndexAt(int row) { return row / perGroup; }
            @Override public int indexInGroupAt(int row) { return row % perGroup; }
        };
        BatchColumn[] columns = new BatchColumn[data.length];
        for (int i = 0; i < data.length; i++) columns[i] = new ListBatchColumn(data[i]);
        return zip.evaluateBatch(new BatchOperatorCall(layout, Arrays.asList(columns)));
    }
}
