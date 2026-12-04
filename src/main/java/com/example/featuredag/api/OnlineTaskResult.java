package com.example.featuredag.api;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/** 一个 task 的目标输出及有序候选输出。 */
public final class OnlineTaskResult {
    private final String taskId;
    private final Map<String, List<?>> featureValues;
    private final List<Map<String, List<?>>> candidateFeatureValues;

    public OnlineTaskResult(String taskId, Map<String, List<?>> featureValues,
                            List<Map<String, List<?>>> candidateFeatureValues) {
        this(taskId, featureValues, candidateFeatureValues, false);
    }

    /** C9：私有输出行的值已经过公共编码器物化冻结，可直接接管其容器。 */
    static OnlineTaskResult fromOwnedEncodedValues(
            String taskId, Map<String, List<?>> features, List<Map<String, List<?>>> rows) {
        return new OnlineTaskResult(taskId, features, rows, true);
    }

    private OnlineTaskResult(String taskId, Map<String, List<?>> features,
                             List<Map<String, List<?>>> rows, boolean owned) {
        this.taskId = FeatureValueCollections.requireId(taskId, "taskId");
        this.featureValues = owned ? Collections.unmodifiableMap(features)
                : FeatureValueCollections.snapshotFeatureMap(features);
        this.candidateFeatureValues = owned ? FeatureValueCollections.freezeOwnedRows(rows)
                : FeatureValueCollections.snapshotRows(rows);
    }

    public String taskId() { return taskId; }
    public Map<String, List<?>> featureValues() { return featureValues; }
    public List<Map<String, List<?>>> candidateFeatureValues() { return candidateFeatureValues; }
}
