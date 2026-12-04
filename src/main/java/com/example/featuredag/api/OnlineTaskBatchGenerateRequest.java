package com.example.featuredag.api;

import java.util.List;

/** 在线分层批请求，组、task 和候选均按输入顺序关联。 */
public final class OnlineTaskBatchGenerateRequest {
    private final String executionId;
    private final List<OnlineTaskGroupInput> groups;

    public OnlineTaskBatchGenerateRequest(String executionId, List<OnlineTaskGroupInput> groups) {
        this(executionId, groups, false);
    }

    /** 同步借用：从构造至最后一次调用返回，调用方须保持特征 Map、值列表及其嵌套数据稳定。 */
    public static OnlineTaskBatchGenerateRequest borrowed(
            String executionId, List<OnlineTaskGroupInput> groups) {
        return new OnlineTaskBatchGenerateRequest(executionId, groups, true);
    }

    private OnlineTaskBatchGenerateRequest(String executionId, List<OnlineTaskGroupInput> groups,
                                           boolean borrowed) {
        this.executionId = FeatureValueCollections.requireId(executionId, "executionId");
        this.groups = borrowed ? List.copyOf(groups)
                : groups.stream().map(OnlineTaskGroupInput::snapshot).toList();
    }

    public String executionId() { return executionId; }
    public List<OnlineTaskGroupInput> groups() { return groups; }
}
