package com.example.featuredag.physical.rewrite;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.physical.CachePolicy;
import com.example.featuredag.physical.ExecutionMode;
import com.example.featuredag.physical.ExecutionStage;
import com.example.featuredag.physical.MaterializationPolicy;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 一次已匹配的物理改写：描述被融合节点、外部输入和最终执行策略（C9/C10）。 */
public final class PhysicalRewrite {
    private final String ruleId;
    private final int priority;
    private final long estimatedBenefit;
    private final String rootNodeId;
    private final List<String> consumedNodeIds;
    private final List<String> externalInputNodeIds;
    private final String executorId;
    private final ExecutionStage executionStage;
    private final ExecutionMode executionMode;
    private final CachePolicy cachePolicy;
    private final MaterializationPolicy materializationPolicy;
    private final boolean failureRecoverySupported;
    private final Map<String, Object> executorConfig;

    public PhysicalRewrite(
            String ruleId,
            int priority,
            long estimatedBenefit,
            String rootNodeId,
            List<String> consumedNodeIds,
            List<String> externalInputNodeIds,
            String executorId,
            ExecutionStage executionStage,
            ExecutionMode executionMode,
            CachePolicy cachePolicy,
            MaterializationPolicy materializationPolicy,
            boolean failureRecoverySupported,
            Map<String, Object> executorConfig) {
        Objects.requireNonNull(ruleId, "ruleId");
        Objects.requireNonNull(rootNodeId, "rootNodeId");
        Objects.requireNonNull(executorId, "executorId");
        Objects.requireNonNull(executionStage, "executionStage");
        Objects.requireNonNull(executionMode, "executionMode");
        Objects.requireNonNull(cachePolicy, "cachePolicy");
        Objects.requireNonNull(materializationPolicy, "materializationPolicy");
        consumedNodeIds = Jdk8Compat.copyOfList(consumedNodeIds);
        externalInputNodeIds = Jdk8Compat.copyOfList(externalInputNodeIds);
        executorConfig = Collections.unmodifiableMap(new LinkedHashMap<>(executorConfig));
        if (!consumedNodeIds.contains(rootNodeId)) {
            throw new IllegalArgumentException("consumedNodeIds must contain rootNodeId");
        }
        this.ruleId = ruleId;
        this.priority = priority;
        this.estimatedBenefit = estimatedBenefit;
        this.rootNodeId = rootNodeId;
        this.consumedNodeIds = consumedNodeIds;
        this.externalInputNodeIds = externalInputNodeIds;
        this.executorId = executorId;
        this.executionStage = executionStage;
        this.executionMode = executionMode;
        this.cachePolicy = cachePolicy;
        this.materializationPolicy = materializationPolicy;
        this.failureRecoverySupported = failureRecoverySupported;
        this.executorConfig = executorConfig;
    }

    public String ruleId() { return ruleId; }
    public int priority() { return priority; }
    public long estimatedBenefit() { return estimatedBenefit; }
    public String rootNodeId() { return rootNodeId; }
    public List<String> consumedNodeIds() { return consumedNodeIds; }
    public List<String> externalInputNodeIds() { return externalInputNodeIds; }
    public String executorId() { return executorId; }
    public ExecutionStage executionStage() { return executionStage; }
    public ExecutionMode executionMode() { return executionMode; }
    public CachePolicy cachePolicy() { return cachePolicy; }
    public MaterializationPolicy materializationPolicy() { return materializationPolicy; }
    public boolean failureRecoverySupported() { return failureRecoverySupported; }
    public Map<String, Object> executorConfig() { return executorConfig; }

    public String getRuleId() { return ruleId; }
    public int getPriority() { return priority; }
    public long getEstimatedBenefit() { return estimatedBenefit; }
    public String getRootNodeId() { return rootNodeId; }
    public List<String> getConsumedNodeIds() { return consumedNodeIds; }
    public List<String> getExternalInputNodeIds() { return externalInputNodeIds; }
    public String getExecutorId() { return executorId; }
    public ExecutionStage getExecutionStage() { return executionStage; }
    public ExecutionMode getExecutionMode() { return executionMode; }
    public CachePolicy getCachePolicy() { return cachePolicy; }
    public MaterializationPolicy getMaterializationPolicy() { return materializationPolicy; }
    public boolean isFailureRecoverySupported() { return failureRecoverySupported; }
    public Map<String, Object> getExecutorConfig() { return executorConfig; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof PhysicalRewrite)) return false;
        PhysicalRewrite that = (PhysicalRewrite) o;
        return priority == that.priority
                && estimatedBenefit == that.estimatedBenefit
                && failureRecoverySupported == that.failureRecoverySupported
                && Objects.equals(ruleId, that.ruleId)
                && Objects.equals(rootNodeId, that.rootNodeId)
                && Objects.equals(consumedNodeIds, that.consumedNodeIds)
                && Objects.equals(externalInputNodeIds, that.externalInputNodeIds)
                && Objects.equals(executorId, that.executorId)
                && executionStage == that.executionStage
                && executionMode == that.executionMode
                && cachePolicy == that.cachePolicy
                && materializationPolicy == that.materializationPolicy
                && Objects.equals(executorConfig, that.executorConfig);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                ruleId,
                priority,
                estimatedBenefit,
                rootNodeId,
                consumedNodeIds,
                externalInputNodeIds,
                executorId,
                executionStage,
                executionMode,
                cachePolicy,
                materializationPolicy,
                failureRecoverySupported,
                executorConfig);
    }

    @Override
    public String toString() {
        return "PhysicalRewrite[ruleId=" + ruleId
                + ", priority=" + priority
                + ", estimatedBenefit=" + estimatedBenefit
                + ", rootNodeId=" + rootNodeId
                + ", consumedNodeIds=" + consumedNodeIds
                + ", externalInputNodeIds=" + externalInputNodeIds
                + ", executorId=" + executorId
                + ", executionStage=" + executionStage
                + ", executionMode=" + executionMode
                + ", cachePolicy=" + cachePolicy
                + ", materializationPolicy=" + materializationPolicy
                + ", failureRecoverySupported=" + failureRecoverySupported
                + ", executorConfig=" + executorConfig
                + "]";
    }
}
