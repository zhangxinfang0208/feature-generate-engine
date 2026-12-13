package com.example.featuredag.operator;

import com.example.featuredag.operator.builtin.ConcatOperator;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class ConcatFlagReuseTest {
    private static final Map<String, String> UNDERSCORE = Collections.singletonMap("delimiter", "_");
    private final ConcatOperator concat = new ConcatOperator();

    @Test
    public void repeatedFlagTuplesReuseStringsWithoutLosingLeadingZerosOrOrder() {
        for (int width = 2; width <= 8; width++) {
            for (int pattern = 0; pattern < (1 << width); pattern++) {
                List<Object> flags = new ArrayList<>();
                StringJoiner expected = new StringJoiner("_");
                for (int bit = width - 1; bit >= 0; bit--) {
                    int value = (pattern >>> bit) & 1;
                    flags.add(value);
                    expected.add(Integer.toString(value));
                }
                Object defaultResult = concat.evaluate(flags);
                assertEquals(expected.toString().replace('_', '#'), defaultResult);
                assertSame(defaultResult, concat.evaluate(new ArrayList<>(flags)));
                flags.add(UNDERSCORE);
                Object first = concat.evaluate(flags);
                assertEquals(expected.toString(), first);
                assertSame(first, concat.evaluate(new ArrayList<>(flags)));
            }
        }
    }

    @Test
    public void sevenCountsAndMixedScalarsKeepTheirExactText() {
        assertEquals("1_0_0_1_1_0_300",
                concat.evaluate(Arrays.asList(1, 0, 0, 1, 1, 0, 300, UNDERSCORE)));
        assertEquals("0_1_-2147483648_2147483647_-9223372036854775808_null_1.0",
                concat.evaluate(Arrays.asList(0, 1, Integer.MIN_VALUE, Integer.MAX_VALUE,
                        Long.MIN_VALUE, null, 1.0, UNDERSCORE)));
        assertEquals("1_0_1_1_1_1_0_0_0",
                concat.evaluate(Arrays.asList(1, 0, 1, 1, 1, 1, 0, 0, 0, UNDERSCORE)));
        assertEquals("0_1.0", concat.evaluate(Arrays.asList(0, 1.0, UNDERSCORE)));
        assertEquals("0_01", concat.evaluate(Arrays.asList(0, "01", UNDERSCORE)));
        assertEquals("1分隔0", concat.evaluate(Arrays.asList(1, 0, Collections.singletonMap("delimiter", "分隔"))));
        assertEquals("01", concat.evaluate(Arrays.asList(0, 1, Collections.singletonMap("delimiter", ""))));
    }

    @Test
    public void batchIsolatesInvalidRowsAndRespectsEachDelimiter() {
        BatchLayout layout = new BatchLayout() {
            public BatchDomain domain() { return BatchDomain.ONLINE_CANDIDATE; }
            public int rowCount() { return 5; }
            public int groupIndexAt(int row) { return 0; }
            public int indexInGroupAt(int row) { return row; }
        };
        BatchOperatorCall call = new BatchOperatorCall(layout, Arrays.asList(
                new ListBatchColumn(Arrays.asList(0, 0, 0, 0, 0)),
                new ListBatchColumn(Arrays.asList(1, Arrays.asList(1), 1, 2, 1)),
                new ListBatchColumn(Arrays.asList(UNDERSCORE, UNDERSCORE,
                        Collections.singletonMap("delimiter", "-"), UNDERSCORE, UNDERSCORE))));
        BatchOperatorResult output = OperatorRegistry.standard().evaluateBatchRecovering("concat", call);
        assertEquals(Collections.singleton(1), output.rowFailures().keySet());
        assertTrue(output.rowFailures().get(1) instanceof IllegalArgumentException);
        assertEquals("0_1", output.values().valueAt(0));
        assertEquals("0-1", output.values().valueAt(2));
        assertEquals("0_2", output.values().valueAt(3));
        assertSame(output.values().valueAt(0), output.values().valueAt(4));
    }
}
