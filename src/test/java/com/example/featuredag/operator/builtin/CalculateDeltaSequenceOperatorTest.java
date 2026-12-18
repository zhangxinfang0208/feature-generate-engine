package com.example.featuredag.operator.builtin;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public final class CalculateDeltaSequenceOperatorTest {
    private final CalculateDeltaSequenceOperator operator = new CalculateDeltaSequenceOperator();

    @Test
    public void rejectsMissingPreparedParametersEvenForEmptySequence() {
        List<Object> arguments = Arrays.<Object>asList(Collections.emptyList(), 10);
        assertThrows(IllegalStateException.class, () -> operator.evaluatePrepared(arguments, null));
        assertEquals(Collections.emptyList(), operator.evaluate(arguments));
    }

    @Test
    public void invalidBaseStillFailsDuringPreparation() {
        List<Object> arguments = Arrays.<Object>asList(Collections.emptyList(), null);
        assertThrows(IllegalArgumentException.class, () -> operator.evaluate(arguments));
    }
}
