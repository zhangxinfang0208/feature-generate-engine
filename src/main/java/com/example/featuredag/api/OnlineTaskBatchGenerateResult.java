package com.example.featuredag.api;

import java.util.List;

/** 分层批结果，groupResults 与请求组顺序一一对应。 */
public record OnlineTaskBatchGenerateResult(String executionId, List<OnlineTaskGroupResult> groupResults) {
    public OnlineTaskBatchGenerateResult {
        executionId = FeatureValueCollections.requireId(executionId, "executionId");
        groupResults = List.copyOf(groupResults);
    }
}
