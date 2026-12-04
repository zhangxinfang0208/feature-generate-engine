package com.example.featuredag.runtime;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ExecutionContextTaskBatchTest {
    @Test
    public void mapsTaskAndCandidateRowsToTheirOwningGroupAndTask() {
        ExecutionContext context = ExecutionContext.onlineTaskBatch(
                "batch",
                Arrays.asList("g0", "g1"),
                Arrays.asList(map("u", "a"), map("u", "b")),
                Arrays.asList(Arrays.asList("t0", "t1"), Collections.singletonList("t2")),
                Arrays.asList(
                        Arrays.asList(map("w", 1), map("w", 2)),
                        Collections.singletonList(map("w", 3))),
                Arrays.asList(
                        Arrays.asList(Arrays.asList(map("s", 10)), Collections.emptyList()),
                        Collections.singletonList(Collections.singletonList(map("s", 20)))));

        assertTrue(context.isOnlineTaskBatch());
        assertEquals(3, context.taskCount());
        assertEquals(0, context.taskGroupIndex(0));
        assertEquals(1, context.taskIndexInGroup(1));
        assertEquals(1, context.taskGroupIndex(2));
        assertEquals(2, context.candidateTaskIndex(1));
        assertEquals(0, context.candidateIndexInTask(1));
    }

    @Test
    public void permitsEmptyGroupsAndTasks() {
        ExecutionContext context = ExecutionContext.onlineTaskBatch(
                "batch", Collections.singletonList("g0"),
                Collections.singletonList(map("u", "a")),
                Collections.singletonList(Collections.emptyList()),
                Collections.singletonList(Collections.emptyList()),
                Collections.singletonList(Collections.emptyList()));
        assertTrue(context.isOnlineTaskBatch());
        assertEquals(0, context.taskCount());
        assertEquals(0, context.candidateCount());
    }

    private static Map<String, Object> map(String key, Object value) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(key, value);
        return map;
    }
}
