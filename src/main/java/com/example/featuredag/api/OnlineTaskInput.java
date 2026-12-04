package com.example.featuredag.api;

import java.util.List;
import java.util.Map;

/** 一个 task 的输入视图；最外层请求决定是否对特征值做快照。 */
public final class OnlineTaskInput {
    private final String taskId;
    private final Map<String, List<?>> taskValues;
    private final List<Map<String, List<?>>> candidates;

    public OnlineTaskInput(String taskId, Map<String, ? extends List<?>> taskValues,
                           List<? extends Map<String, ? extends List<?>>> candidates) {
        this.taskId = FeatureValueCollections.requireId(taskId, "taskId");
        this.taskValues = FeatureValueCollections.borrowedFeatureMap(taskValues);
        this.candidates = FeatureValueCollections.borrowedFeatureRows(candidates);
    }

    private OnlineTaskInput(OnlineTaskInput input) {
        this.taskId = input.taskId;
        this.taskValues = FeatureValueCollections.snapshotFeatureMap(input.taskValues);
        this.candidates = FeatureValueCollections.snapshotRows(input.candidates);
    }

    OnlineTaskInput snapshot() { return new OnlineTaskInput(this); }
    public String taskId() { return taskId; }
    public Map<String, List<?>> taskValues() { return taskValues; }
    public List<Map<String, List<?>>> candidates() { return candidates; }
}
