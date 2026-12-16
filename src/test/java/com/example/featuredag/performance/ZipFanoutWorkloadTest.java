package com.example.featuredag.performance;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class ZipFanoutWorkloadTest {
    @Test
    public void differentExpressionCountsProduceAllNamedOutputs() throws Exception {
        for (int distinct : new int[]{1, 5, 20}) {
            ZipFanoutWorkload task = new ZipFanoutWorkload(16, 20, distinct, false, true);
            for (int seed = 0; seed < 4; seed++) assertEquals(64000L, task.verify(seed));
        }
    }

    @Test
    public void matchesAndFanoutCanVaryAtEqualTotalVolume() throws Exception {
        assertEquals(64000L, new ZipFanoutWorkload(64, 5, 5, false, true).verify(1));
        assertEquals(73000L, new ZipFanoutWorkload(365, 1, 1, false, true).verify(2));
    }

    @Test
    public void noMatchAndMissingHaveDifferentOutputSemantics() throws Exception {
        assertEquals(0L, new ZipFanoutWorkload(0, 2, 2, false, true).verify(0));
        assertEquals(3200L, new ZipFanoutWorkload(16, 2, 2, true, true).verify(3));
    }

    @Test
    public void mixedHitsAndFractionalHoursMatchRawValues() throws Exception {
        ZipFanoutWorkload job = new ZipFanoutWorkload(-1, 4, 3, false, false);
        for (int seed = 0; seed < 4; seed++) assertEquals(16200L, job.verify(seed));
    }

    @Test
    public void missingHalfRemainsExactWhenThreeKeysFit() throws Exception {
        ZipFanoutWorkload task = new ZipFanoutWorkload(100, 1, 1, true, true);
        for (int seed = 0; seed < 4; seed++) assertEquals(10000L, task.verify(seed));
    }

    @Test
    public void bothPlansMatchTheOracleForEmptyMissingAndFractionalInputs() throws Exception {
        for (boolean fusion : new boolean[]{false, true}) {
            assertEquals(0L, new ZipFanoutWorkload(0, 2, 2, false, true, fusion).verify(0));
            assertEquals(3200L, new ZipFanoutWorkload(16, 2, 2, true, true, fusion).verify(2));
            assertEquals(16200L, new ZipFanoutWorkload(-1, 4, 3, false, false, fusion).verify(3));
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsImpossibleMatchCount() throws Exception {
        new ZipFanoutWorkload(366, 1, 1, false, true);
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsMoreExpressionsThanTargets() throws Exception {
        new ZipFanoutWorkload(1, 1, 2, false, true);
    }
}
