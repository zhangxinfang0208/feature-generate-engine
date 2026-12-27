package com.example.featuredag.operator;

import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

import static org.junit.Assert.*;

public class BatchOperatorResultCompatibilityTest {
    @Test public void keepsTwoRecordComponentsForExistingPatternMatches() {
        // record 的每个组件对应一个实例字段，使用 Java 8 反射接口检查解构元数。
        long components = Arrays.stream(BatchOperatorResult.class.getDeclaredFields())
                .filter(field -> !Modifier.isStatic(field.getModifiers())).count();
        assertEquals(2L, components);
    }

    @Test public void measuredOutputPreservesColumnFastPathAndFailurePositions() {
        BatchOperatorResultBuilder builder = new BatchOperatorResultBuilder(2);
        RuntimeException failure = new IllegalArgumentException("bad row");
        builder.addValue("ok");
        builder.addFailure(failure);
        PositionReuseStats stats = new PositionReuseStats(3, 3, 1, 1, 0);
        BatchOperatorResult result = builder.build(stats);
        assertSame(stats, result.positionReuseStats());
        assertTrue(result.values() instanceof ListBatchColumn);
        assertEquals("ok", result.values().valueAt(0));
        assertNull(result.values().valueAt(1));
        assertSame(failure, result.rowFailures().get(1));
        assertNull(new BatchOperatorResult(new ListBatchColumn(Collections.emptyList())).positionReuseStats());
    }
}
