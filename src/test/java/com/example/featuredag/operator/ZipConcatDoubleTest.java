package com.example.featuredag.operator;

import com.example.featuredag.operator.builtin.CalculateDeltaSequenceOperator;
import com.example.featuredag.operator.builtin.ZipConcatOperator;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.Assert.assertEquals;

public final class ZipConcatDoubleTest {
    private final ZipConcatOperator zip = new ZipConcatOperator();

    @Test
    public void preservesDoubleTextAtFormatBoundaries() {
        List<Double> values = Arrays.asList(
                0.0, -0.0, 1.0, -1.0, 8760.0, 9_999_999.0, -9_999_999.0,
                10_000_000.0, -10_000_000.0, Math.nextDown(10_000_000.0),
                Math.nextUp(1.0), -2.75, 0.001, 0.0001, Double.MIN_VALUE,
                Double.MAX_VALUE, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY);
        checkAgainstJdk(values, "素材", "::");
        checkAgainstJdk(values, "id#123", "");
    }

    @Test
    public void preservesMixedIntegralAndFractionalValues() {
        Random random = new Random(42021L);
        List<Double> values = new ArrayList<Double>();
        for (int i = 0; i < 2000; i++) {
            int whole = random.nextInt(24_000_001) - 12_000_000;
            values.add((double) whole);
            values.add(whole + 0.125);
            values.add(Double.longBitsToDouble(random.nextLong()));
        }
        checkAgainstJdk(values, "id#tag", "#");
    }

    @Test
    public void keepsDecimalSuffixForRoundedHoursInNestedZip() {
        Object pairs = zip.evaluate(Arrays.<Object>asList(
                Arrays.asList("A", "B", "C"), Arrays.asList(1L, 2L, 3L)));
        Map<String, Integer> options = new HashMap<String, Integer>();
        options.put("divisor", 3600);
        options.put("need_ceil", 1);
        Object hours = new CalculateDeltaSequenceOperator().evaluate(Arrays.<Object>asList(
                Arrays.asList(3601.0, 3599.0, 10_800.0), 3600.0, options));
        assertEquals(Arrays.asList("A#1#0.0", "B#2#1.0", "C#3#-2.0"),
                zip.evaluate(Arrays.asList(pairs, hours)));
    }

    private void checkAgainstJdk(List<Double> values, String prefix, String delimiter) {
        List<String> expected = new ArrayList<String>();
        for (Double value : values) {
            expected.add(prefix + delimiter + FloatingDecimalText.formatDouble(value.doubleValue()));
        }
        assertEquals(expected, zip.evaluate(Arrays.<Object>asList(
                Collections.nCopies(values.size(), prefix), values,
                Collections.singletonMap("delimiter", delimiter))));
    }
}
