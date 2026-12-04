package com.example.featuredag.api;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/** 组级特征与按输入顺序排列的 task 结果。 */
public final class OnlineTaskGroupResult {
    private final String executionId;
    private final Map<String, List<?>> featureValues;
    private final List<OnlineTaskResult> taskResults;

    public OnlineTaskGroupResult(String executionId, Map<String, List<?>> featureValues,
                            List<OnlineTaskResult> taskResults) {
        this(executionId, featureValues, taskResults, false);
    }

    /** C9：私有输出行的值已经过公共编码器物化冻结，可直接接管其容器。 */
    static OnlineTaskGroupResult fromOwnedEncodedValues(
            String executionId, Map<String, List<?>> features, List<OnlineTaskResult> tasks) {
        return new OnlineTaskGroupResult(executionId, features, tasks, true);
    }

    private OnlineTaskGroupResult(String executionId, Map<String, List<?>> features,
                             List<OnlineTaskResult> tasks, boolean owned) {
        this.executionId = FeatureValueCollections.requireId(executionId, "executionId");
        this.featureValues = owned ? Collections.unmodifiableMap(features)
                : FeatureValueCollections.snapshotFeatureMap(features);
        this.taskResults = List.copyOf(tasks);
    }

    public String executionId() { return executionId; }
    public Map<String, List<?>> featureValues() { return featureValues; }
    public List<OnlineTaskResult> taskResults() { return taskResults; }
}
