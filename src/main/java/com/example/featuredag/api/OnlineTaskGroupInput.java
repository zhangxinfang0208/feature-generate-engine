package com.example.featuredag.api;

import java.util.List;
import java.util.Map;

/** 一份 USER/SCENE 快照及其有序 task 列表。 */
public final class OnlineTaskGroupInput {
    private final String executionId;
    private final Map<String, List<?>> sharedValues;
    private final List<OnlineTaskInput> tasks;

    public OnlineTaskGroupInput(String executionId, Map<String, ? extends List<?>> sharedValues,
                                List<OnlineTaskInput> tasks) {
        this.executionId = FeatureValueCollections.requireId(executionId, "executionId");
        this.sharedValues = FeatureValueCollections.borrowedFeatureMap(sharedValues);
        this.tasks = List.copyOf(tasks);
    }

    private OnlineTaskGroupInput(OnlineTaskGroupInput input) {
        this.executionId = input.executionId;
        this.sharedValues = FeatureValueCollections.snapshotFeatureMap(input.sharedValues);
        this.tasks = input.tasks.stream().map(OnlineTaskInput::snapshot).toList();
    }

    OnlineTaskGroupInput snapshot() { return new OnlineTaskGroupInput(this); }
    public String executionId() { return executionId; }
    public Map<String, List<?>> sharedValues() { return sharedValues; }
    public List<OnlineTaskInput> tasks() { return tasks; }
}
