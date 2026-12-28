package com.example.featuredag.runtime;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.operator.BatchDomain;
import com.example.featuredag.physical.CachePolicy;
import com.example.featuredag.physical.ExecutionStage;

import java.beans.ConstructorProperties;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/** 不携带结果值和异常对象的物理节点诊断快照。 */
public final class NodeExecutionSnapshot {
    private final String physicalNodeId;
    private final String executorId;
    private final OperatorInvocationKind operatorInvocationKind;
    private final BatchDomain batchDomain;
    private final int batchRowCount;
    private final ExecutionStage executionStage;
    private final CachePolicy cachePolicy;
    private final ExecutionStatus status;
    private final long durationNanos;
    private final Map<CacheKind, CacheStats> cacheStats;
    private final int inputCount;
    private final int uniqueInputCount;
    private final boolean fallbackUsed;
    private final int operatorFailureCount;
    private final int fallbackCount;
    private final String errorType;

    @ConstructorProperties({
            "physicalNodeId", "executorId", "operatorInvocationKind", "batchDomain", "batchRowCount",
            "executionStage", "cachePolicy", "status", "durationNanos", "cacheStats", "inputCount",
            "uniqueInputCount", "fallbackUsed", "operatorFailureCount", "fallbackCount", "errorType"
    })
    public NodeExecutionSnapshot(
            String physicalNodeId,
            String executorId,
            OperatorInvocationKind operatorInvocationKind,
            BatchDomain batchDomain,
            int batchRowCount,
            ExecutionStage executionStage,
            CachePolicy cachePolicy,
            ExecutionStatus status,
            long durationNanos,
            Map<CacheKind, CacheStats> cacheStats,
            int inputCount,
            int uniqueInputCount,
            boolean fallbackUsed,
            int operatorFailureCount,
            int fallbackCount,
            String errorType) {
        Objects.requireNonNull(physicalNodeId, "physicalNodeId");
        Objects.requireNonNull(executorId, "executorId");
        if (batchRowCount < 0) {
            throw new IllegalArgumentException("batchRowCount must not be negative");
        }
        if (operatorInvocationKind == null) {
            if (batchDomain != null || batchRowCount != 0) {
                throw new IllegalArgumentException(
                        "Non-operator nodes must not contain Batch diagnostics");
            }
        } else if (operatorInvocationKind.isBatch()) {
            Objects.requireNonNull(batchDomain, "batchDomain");
        } else if (batchDomain != null || batchRowCount != 0) {
            throw new IllegalArgumentException(
                    "Non-Batch invocation must not contain Batch diagnostics");
        }
        Objects.requireNonNull(executionStage, "executionStage");
        Objects.requireNonNull(cachePolicy, "cachePolicy");
        Objects.requireNonNull(status, "status");
        if (durationNanos < 0) throw new IllegalArgumentException("durationNanos must not be negative");
        if (inputCount < 0 || uniqueInputCount < 0 || uniqueInputCount > inputCount) {
            throw new IllegalArgumentException("Invalid dedup counters");
        }
        if (operatorFailureCount < 0 || fallbackCount < 0) {
            throw new IllegalArgumentException("Recovery counters must not be negative");
        }
        Objects.requireNonNull(cacheStats, "cacheStats");
        Map<CacheKind, CacheStats> normalizedCacheStats;
        if (cacheStats.isEmpty()) {
            normalizedCacheStats = Jdk8Compat.<CacheKind, CacheStats>mapOf();
        } else {
            EnumMap<CacheKind, CacheStats> copy = new EnumMap<CacheKind, CacheStats>(CacheKind.class);
            copy.putAll(cacheStats);
            normalizedCacheStats = Collections.unmodifiableMap(copy);
        }

        this.physicalNodeId = physicalNodeId;
        this.executorId = executorId;
        this.operatorInvocationKind = operatorInvocationKind;
        this.batchDomain = batchDomain;
        this.batchRowCount = batchRowCount;
        this.executionStage = executionStage;
        this.cachePolicy = cachePolicy;
        this.status = status;
        this.durationNanos = durationNanos;
        this.cacheStats = normalizedCacheStats;
        this.inputCount = inputCount;
        this.uniqueInputCount = uniqueInputCount;
        this.fallbackUsed = fallbackUsed;
        this.operatorFailureCount = operatorFailureCount;
        this.fallbackCount = fallbackCount;
        this.errorType = errorType;
    }

    /** 保留新增调用路径诊断前的构造形式，非算子节点和旧调用方默认无调用路径。 */
    public NodeExecutionSnapshot(
            String physicalNodeId,
            String executorId,
            ExecutionStage executionStage,
            CachePolicy cachePolicy,
            ExecutionStatus status,
            long durationNanos,
            Map<CacheKind, CacheStats> cacheStats,
            int inputCount,
            int uniqueInputCount,
            boolean fallbackUsed,
            String errorType) {
        this(
                physicalNodeId,
                executorId,
                null,
                null,
                0,
                executionStage,
                cachePolicy,
                status,
                durationNanos,
                cacheStats,
                inputCount,
                uniqueInputCount,
                fallbackUsed,
                0,
                0,
                errorType);
    }

    public String physicalNodeId() { return physicalNodeId; }
    public String executorId() { return executorId; }
    public OperatorInvocationKind operatorInvocationKind() { return operatorInvocationKind; }
    public BatchDomain batchDomain() { return batchDomain; }
    public int batchRowCount() { return batchRowCount; }
    public ExecutionStage executionStage() { return executionStage; }
    public CachePolicy cachePolicy() { return cachePolicy; }
    public ExecutionStatus status() { return status; }
    public long durationNanos() { return durationNanos; }
    public Map<CacheKind, CacheStats> cacheStats() { return cacheStats; }
    public int inputCount() { return inputCount; }
    public int uniqueInputCount() { return uniqueInputCount; }
    public boolean fallbackUsed() { return fallbackUsed; }
    public int operatorFailureCount() { return operatorFailureCount; }
    public int fallbackCount() { return fallbackCount; }
    public String errorType() { return errorType; }

    // JavaBean getters preserve default Jackson serialization parity with the original Java record.
    public String getPhysicalNodeId() { return physicalNodeId; }
    public String getExecutorId() { return executorId; }
    public OperatorInvocationKind getOperatorInvocationKind() { return operatorInvocationKind; }
    public BatchDomain getBatchDomain() { return batchDomain; }
    public int getBatchRowCount() { return batchRowCount; }
    public ExecutionStage getExecutionStage() { return executionStage; }
    public CachePolicy getCachePolicy() { return cachePolicy; }
    public ExecutionStatus getStatus() { return status; }
    public long getDurationNanos() { return durationNanos; }
    public Map<CacheKind, CacheStats> getCacheStats() { return cacheStats; }
    public int getInputCount() { return inputCount; }
    public int getUniqueInputCount() { return uniqueInputCount; }
    public boolean isFallbackUsed() { return fallbackUsed; }
    public int getOperatorFailureCount() { return operatorFailureCount; }
    public int getFallbackCount() { return fallbackCount; }
    public String getErrorType() { return errorType; }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof NodeExecutionSnapshot)) return false;
        NodeExecutionSnapshot other = (NodeExecutionSnapshot) obj;
        return batchRowCount == other.batchRowCount
                && durationNanos == other.durationNanos
                && inputCount == other.inputCount
                && uniqueInputCount == other.uniqueInputCount
                && fallbackUsed == other.fallbackUsed
                && operatorFailureCount == other.operatorFailureCount
                && fallbackCount == other.fallbackCount
                && Objects.equals(physicalNodeId, other.physicalNodeId)
                && Objects.equals(executorId, other.executorId)
                && Objects.equals(operatorInvocationKind, other.operatorInvocationKind)
                && Objects.equals(batchDomain, other.batchDomain)
                && Objects.equals(executionStage, other.executionStage)
                && Objects.equals(cachePolicy, other.cachePolicy)
                && Objects.equals(status, other.status)
                && Objects.equals(cacheStats, other.cacheStats)
                && Objects.equals(errorType, other.errorType);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                physicalNodeId,
                executorId,
                operatorInvocationKind,
                batchDomain,
                batchRowCount,
                executionStage,
                cachePolicy,
                status,
                durationNanos,
                cacheStats,
                inputCount,
                uniqueInputCount,
                fallbackUsed,
                operatorFailureCount,
                fallbackCount,
                errorType);
    }

    @Override
    public String toString() {
        return "NodeExecutionSnapshot[physicalNodeId=" + physicalNodeId
                + ", executorId=" + executorId
                + ", operatorInvocationKind=" + operatorInvocationKind
                + ", batchDomain=" + batchDomain
                + ", batchRowCount=" + batchRowCount
                + ", executionStage=" + executionStage
                + ", cachePolicy=" + cachePolicy
                + ", status=" + status
                + ", durationNanos=" + durationNanos
                + ", cacheStats=" + cacheStats
                + ", inputCount=" + inputCount
                + ", uniqueInputCount=" + uniqueInputCount
                + ", fallbackUsed=" + fallbackUsed
                + ", operatorFailureCount=" + operatorFailureCount
                + ", fallbackCount=" + fallbackCount
                + ", errorType=" + errorType + "]";
    }
}
