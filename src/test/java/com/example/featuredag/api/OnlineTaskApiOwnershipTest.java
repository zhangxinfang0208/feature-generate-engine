package com.example.featuredag.api;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class OnlineTaskApiOwnershipTest {
    @Test
    public void snapshotRequestRecursivelyFreezesNestedInput() {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("kind", "a");
        List<Object> sequence = new ArrayList<>();
        sequence.add(event);
        Map<String, List<?>> taskValues = new LinkedHashMap<>();
        taskValues.put("weight", Arrays.asList(10));
        taskValues.put("events", sequence);
        List<OnlineTaskInput> tasks = new ArrayList<>();
        tasks.add(new OnlineTaskInput("t1", taskValues, List.of()));
        List<OnlineTaskGroupInput> groups = new ArrayList<>();
        groups.add(new OnlineTaskGroupInput("g1", Map.of("user", List.of("u")), tasks));

        OnlineTaskBatchGenerateRequest request = new OnlineTaskBatchGenerateRequest("exec", groups);
        event.put("kind", "changed");
        sequence.add("later");
        tasks.clear();
        groups.clear();

        assertEquals("a", ((Map<?, ?>) request.groups().get(0).tasks().get(0)
                .taskValues().get("events").get(0)).get("kind"));
        assertEquals(1, request.groups().get(0).tasks().get(0).taskValues().get("events").size());
        assertThrows(UnsupportedOperationException.class,
                () -> ((Map<?, ?>) request.groups().get(0).tasks().get(0)
                        .taskValues().get("events").get(0)).clear());
    }

    @Test
    public void borrowedRequestPreservesOuterOrderAndLiveViews() {
        Map<String, List<?>> shared = new LinkedHashMap<>();
        List<Object> values = new ArrayList<>();
        values.add("before");
        shared.put("user", values);
        List<OnlineTaskInput> tasks = new ArrayList<>();
        tasks.add(new OnlineTaskInput("t1", Map.of(), List.of()));
        List<OnlineTaskGroupInput> groups = new ArrayList<>();
        groups.add(new OnlineTaskGroupInput("g1", shared, tasks));
        OnlineTaskBatchGenerateRequest request = OnlineTaskBatchGenerateRequest.borrowed("exec", groups);
        values.set(0, "after");
        assertEquals("after", request.groups().get(0).sharedValues().get("user").get(0));
        assertEquals("t1", request.groups().get(0).tasks().get(0).taskId());
        assertTrue(request.groups() != groups);
    }

    @Test
    public void rejectsBlankIds() {
        assertThrows(IllegalArgumentException.class,
                () -> new OnlineTaskBatchGenerateRequest(" ", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new OnlineTaskGroupInput(" ", Map.of(), List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new OnlineTaskInput(" ", Map.of(), List.of()));
    }
}
