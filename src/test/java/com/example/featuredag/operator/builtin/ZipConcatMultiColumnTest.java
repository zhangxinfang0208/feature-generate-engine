package com.example.featuredag.operator.builtin;

import com.example.featuredag.operator.FloatingDecimalText;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.runtime.ExternalValueMaterializer;
import org.junit.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

public class ZipConcatMultiColumnTest {
    private final ZipConcatOperator zip = new ZipConcatOperator();

    /** A boxed read here turns an allocation regression into a failing test. */
    private static final class PrimitiveColumn extends AbstractList<Double> implements DoubleSequence {
        private final double[] values;

        PrimitiveColumn(double... values) { this.values = values; }

        @Override public int size() { return values.length; }
        @Override public double doubleAt(int index) { return values[index]; }
        @Override public Double get(int index) { throw new AssertionError("boxed delta read"); }
    }

    @Test public void primitiveColumnsPreserveJdkTextAtAnyPosition() {
        double[] values = {0.0, -0.0, 1.0, -3.0, 9999999.0, -9999999.0, 1e7, -1e7,
                Math.nextDown(1e7), 0.001, 0.0001, -2.75, Double.MIN_VALUE, Double.MAX_VALUE,
                Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
        PrimitiveColumn column = new PrimitiveColumn(values);
        List<String> expected = new ArrayList<String>();
        for (double value : values) {
            String text = FloatingDecimalText.formatDouble(value);
            expected.add(text + "::素材::" + text + "::" + text);
        }
        assertEquals(expected, zip.evaluate(Arrays.<Object>asList(column,
                Collections.nCopies(values.length, "素材"), column, column,
                Collections.singletonMap("delimiter", "::"))));
    }

    @Test public void borrowedSlicesAndRealDeltasProduceIndependentStrings() {
        List<String> ids = Arrays.asList("A", "B");
        List<Integer> positions = Arrays.asList(1, 0, 1);
        SliceByIndicesOperator slice = new SliceByIndicesOperator();
        Object selected = slice.evaluate(Arrays.<Object>asList(SequenceList.borrowed(ids), positions));
        Object tags = slice.evaluate(Arrays.<Object>asList(
                SequenceList.borrowed(Arrays.asList("01", "02")), positions));
        Object hours = new CalculateDeltaSequenceOperator().evaluate(
                Arrays.<Object>asList(Arrays.asList(3.0, 10.0, 10.25), 10.0));
        List<?> result = (List<?>) zip.evaluate(Arrays.asList(selected, tags, hours));
        ids.set(1, "mutated");
        assertEquals(Arrays.asList("B#02#7.0", "A#01#0.0", "B#02#-0.25"), result);
        assertThrows(UnsupportedOperationException.class, () -> result.set(0, null));
        ExternalValueMaterializer output = new ExternalValueMaterializer();
        assertSame(result, output.materializeRaw(result));
        assertEquals(Collections.singletonList("B#02#7.0"), output.materializeRaw(result, 1));
    }

    @Test public void externalViewTakesPrecedenceOverList() {
        class View extends AbstractList<Object> implements OperatorSequence {
            @Override public int size() { return 2; }
            @Override public Object get(int index) { throw new AssertionError("wrong view"); }
            @Override public Object elementAt(int index) { return index == 0 ? "x" : null; }
            @Override public OperatorSequence filterByColumn(String column, Object value) {
                throw new UnsupportedOperationException();
            }
        }
        View view = new View();
        assertEquals(Arrays.asList("x#1#1.0", "null#2#2.0"), zip.evaluate(Arrays.<Object>asList(
                view, Arrays.asList(1, 2), new PrimitiveColumn(1, 2))));
        assertEquals(Arrays.asList("x#1.0", "null#2.0"), zip.evaluate(Arrays.<Object>asList(
                view, new PrimitiveColumn(1, 2))));
    }
}
