package com.example.featuredag.runtime;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.physical.ExecutionEnvironment;

import java.beans.ConstructorProperties;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 一次公共 generate 调用的不可变诊断产物。
 * 仅包含结构、计数和耗时，不包含特征值、缓存 key 或 Throwable。
 */
public final class ExecutionDiagnostics {
    private final String planId;
    private final String featureSetName;
    private final String version;
    private final String executionId;
    private final ExecutionEnvironment environment;
    private final ExecutionStatus status;
    private final ExecutionPhase failurePhase;
    private final String errorType;
    private final boolean sampled;
    private final boolean slow;
    private final ObservationDetailLevel detailLevel;
    private final long totalDurationNanos;
    private final long decodeDurationNanos;
    private final long runtimeDurationNanos;
    private final long encodeDurationNanos;
    private final int groupCount;
    private final int candidateCount;
    private final int offlineRowCount;
    private final int sourceSequenceCount;
    private final long sourceSequenceElementCount;
    private final int maxSourceSequenceLength;
    private final int physicalNodeCount;
    private final int logicalNodeCount;
    private final int fusedPhysicalNodeCount;
    private final Map<CacheKind, CacheStats> cacheStats;
    private final List<NodeExecutionSnapshot> nodes;

    @ConstructorProperties({
            "planId", "featureSetName", "version", "executionId", "environment",
            "status", "failurePhase", "errorType", "sampled", "slow", "detailLevel",
            "totalDurationNanos", "decodeDurationNanos", "runtimeDurationNanos", "encodeDurationNanos",
            "groupCount", "candidateCount", "offlineRowCount",
            "sourceSequenceCount", "sourceSequenceElementCount", "maxSourceSequenceLength",
            "physicalNodeCount", "logicalNodeCount", "fusedPhysicalNodeCount", "cacheStats", "nodes"
    })
    public ExecutionDiagnostics(
            String planId,
            String featureSetName,
            String version,
            String executionId,
            ExecutionEnvironment environment,
            ExecutionStatus status,
            ExecutionPhase failurePhase,
            String errorType,
            boolean sampled,
            boolean slow,
            ObservationDetailLevel detailLevel,
            long totalDurationNanos,
            long decodeDurationNanos,
            long runtimeDurationNanos,
            long encodeDurationNanos,
            int groupCount,
            int candidateCount,
            int offlineRowCount,
            int sourceSequenceCount,
            long sourceSequenceElementCount,
            int maxSourceSequenceLength,
            int physicalNodeCount,
            int logicalNodeCount,
            int fusedPhysicalNodeCount,
            Map<CacheKind, CacheStats> cacheStats,
            List<NodeExecutionSnapshot> nodes) {
        Objects.requireNonNull(planId, "planId");
        Objects.requireNonNull(featureSetName, "featureSetName");
        Objects.requireNonNull(version, "version");
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(environment, "environment");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(failurePhase, "failurePhase");
        Objects.requireNonNull(detailLevel, "detailLevel");
        if (totalDurationNanos < 0 || decodeDurationNanos < 0
                || runtimeDurationNanos < 0 || encodeDurationNanos < 0) {
            throw new IllegalArgumentException("Execution durations must not be negative");
        }
        if (groupCount < 0 || candidateCount < 0 || offlineRowCount < 0
                || sourceSequenceCount < 0 || sourceSequenceElementCount < 0
                || maxSourceSequenceLength < 0
                || physicalNodeCount < 0 || logicalNodeCount < 0
                || fusedPhysicalNodeCount < 0) {
            throw new IllegalArgumentException("Execution counters must not be negative");
        }
        if (maxSourceSequenceLength > sourceSequenceElementCount) {
            throw new IllegalArgumentException(
                    "Maximum source sequence length exceeds total sequence elements");
        }
        if (status == ExecutionStatus.SUCCESS
                && (failurePhase != ExecutionPhase.NONE || errorType != null)) {
            throw new IllegalArgumentException("Successful diagnostics must not contain a failure");
        }
        if (status == ExecutionStatus.FAILED
                && (failurePhase == ExecutionPhase.NONE || errorType == null)) {
            throw new IllegalArgumentException("Failed diagnostics must identify the failure");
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
        List<NodeExecutionSnapshot> normalizedNodes = Jdk8Compat.copyOfList(nodes);

        this.planId = planId;
        this.featureSetName = featureSetName;
        this.version = version;
        this.executionId = executionId;
        this.environment = environment;
        this.status = status;
        this.failurePhase = failurePhase;
        this.errorType = errorType;
        this.sampled = sampled;
        this.slow = slow;
        this.detailLevel = detailLevel;
        this.totalDurationNanos = totalDurationNanos;
        this.decodeDurationNanos = decodeDurationNanos;
        this.runtimeDurationNanos = runtimeDurationNanos;
        this.encodeDurationNanos = encodeDurationNanos;
        this.groupCount = groupCount;
        this.candidateCount = candidateCount;
        this.offlineRowCount = offlineRowCount;
        this.sourceSequenceCount = sourceSequenceCount;
        this.sourceSequenceElementCount = sourceSequenceElementCount;
        this.maxSourceSequenceLength = maxSourceSequenceLength;
        this.physicalNodeCount = physicalNodeCount;
        this.logicalNodeCount = logicalNodeCount;
        this.fusedPhysicalNodeCount = fusedPhysicalNodeCount;
        this.cacheStats = normalizedCacheStats;
        this.nodes = normalizedNodes;
    }

    public String planId() { return planId; }
    public String featureSetName() { return featureSetName; }
    public String version() { return version; }
    public String executionId() { return executionId; }
    public ExecutionEnvironment environment() { return environment; }
    public ExecutionStatus status() { return status; }
    public ExecutionPhase failurePhase() { return failurePhase; }
    public String errorType() { return errorType; }
    public boolean sampled() { return sampled; }
    public boolean slow() { return slow; }
    public ObservationDetailLevel detailLevel() { return detailLevel; }
    public long totalDurationNanos() { return totalDurationNanos; }
    public long decodeDurationNanos() { return decodeDurationNanos; }
    public long runtimeDurationNanos() { return runtimeDurationNanos; }
    public long encodeDurationNanos() { return encodeDurationNanos; }
    public int groupCount() { return groupCount; }
    public int candidateCount() { return candidateCount; }
    public int offlineRowCount() { return offlineRowCount; }
    public int sourceSequenceCount() { return sourceSequenceCount; }
    public long sourceSequenceElementCount() { return sourceSequenceElementCount; }
    public int maxSourceSequenceLength() { return maxSourceSequenceLength; }
    public int physicalNodeCount() { return physicalNodeCount; }
    public int logicalNodeCount() { return logicalNodeCount; }
    public int fusedPhysicalNodeCount() { return fusedPhysicalNodeCount; }
    public Map<CacheKind, CacheStats> cacheStats() { return cacheStats; }
    public List<NodeExecutionSnapshot> nodes() { return nodes; }

    // JavaBean getters preserve default Jackson serialization parity with the original Java record.
    public String getPlanId() { return planId; }
    public String getFeatureSetName() { return featureSetName; }
    public String getVersion() { return version; }
    public String getExecutionId() { return executionId; }
    public ExecutionEnvironment getEnvironment() { return environment; }
    public ExecutionStatus getStatus() { return status; }
    public ExecutionPhase getFailurePhase() { return failurePhase; }
    public String getErrorType() { return errorType; }
    public boolean isSampled() { return sampled; }
    public boolean isSlow() { return slow; }
    public ObservationDetailLevel getDetailLevel() { return detailLevel; }
    public long getTotalDurationNanos() { return totalDurationNanos; }
    public long getDecodeDurationNanos() { return decodeDurationNanos; }
    public long getRuntimeDurationNanos() { return runtimeDurationNanos; }
    public long getEncodeDurationNanos() { return encodeDurationNanos; }
    public int getGroupCount() { return groupCount; }
    public int getCandidateCount() { return candidateCount; }
    public int getOfflineRowCount() { return offlineRowCount; }
    public int getSourceSequenceCount() { return sourceSequenceCount; }
    public long getSourceSequenceElementCount() { return sourceSequenceElementCount; }
    public int getMaxSourceSequenceLength() { return maxSourceSequenceLength; }
    public int getPhysicalNodeCount() { return physicalNodeCount; }
    public int getLogicalNodeCount() { return logicalNodeCount; }
    public int getFusedPhysicalNodeCount() { return fusedPhysicalNodeCount; }
    public Map<CacheKind, CacheStats> getCacheStats() { return cacheStats; }
    public List<NodeExecutionSnapshot> getNodes() { return nodes; }

    public long cacheLookups() {
        return cacheStats.values().stream().mapToLong(CacheStats::lookups).sum();
    }

    public long cacheHits() {
        return cacheStats.values().stream().mapToLong(CacheStats::hits).sum();
    }

    public long cacheMisses() {
        return cacheStats.values().stream().mapToLong(CacheStats::misses).sum();
    }

    public double cacheHitRate() {
        long lookups = cacheLookups();
        return lookups == 0 ? 0.0 : (double) cacheHits() / lookups;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof ExecutionDiagnostics)) return false;
        ExecutionDiagnostics other = (ExecutionDiagnostics) obj;
        return sampled == other.sampled
                && slow == other.slow
                && totalDurationNanos == other.totalDurationNanos
                && decodeDurationNanos == other.decodeDurationNanos
                && runtimeDurationNanos == other.runtimeDurationNanos
                && encodeDurationNanos == other.encodeDurationNanos
                && groupCount == other.groupCount
                && candidateCount == other.candidateCount
                && offlineRowCount == other.offlineRowCount
                && sourceSequenceCount == other.sourceSequenceCount
                && sourceSequenceElementCount == other.sourceSequenceElementCount
                && maxSourceSequenceLength == other.maxSourceSequenceLength
                && physicalNodeCount == other.physicalNodeCount
                && logicalNodeCount == other.logicalNodeCount
                && fusedPhysicalNodeCount == other.fusedPhysicalNodeCount
                && Objects.equals(planId, other.planId)
                && Objects.equals(featureSetName, other.featureSetName)
                && Objects.equals(version, other.version)
                && Objects.equals(executionId, other.executionId)
                && Objects.equals(environment, other.environment)
                && Objects.equals(status, other.status)
                && Objects.equals(failurePhase, other.failurePhase)
                && Objects.equals(errorType, other.errorType)
                && Objects.equals(detailLevel, other.detailLevel)
                && Objects.equals(cacheStats, other.cacheStats)
                && Objects.equals(nodes, other.nodes);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                planId,
                featureSetName,
                version,
                executionId,
                environment,
                status,
                failurePhase,
                errorType,
                sampled,
                slow,
                detailLevel,
                totalDurationNanos,
                decodeDurationNanos,
                runtimeDurationNanos,
                encodeDurationNanos,
                groupCount,
                candidateCount,
                offlineRowCount,
                sourceSequenceCount,
                sourceSequenceElementCount,
                maxSourceSequenceLength,
                physicalNodeCount,
                logicalNodeCount,
                fusedPhysicalNodeCount,
                cacheStats,
                nodes);
    }

    @Override
    public String toString() {
        return "ExecutionDiagnostics[planId=" + planId
                + ", featureSetName=" + featureSetName
                + ", version=" + version
                + ", executionId=" + executionId
                + ", environment=" + environment
                + ", status=" + status
                + ", failurePhase=" + failurePhase
                + ", errorType=" + errorType
                + ", sampled=" + sampled
                + ", slow=" + slow
                + ", detailLevel=" + detailLevel
                + ", totalDurationNanos=" + totalDurationNanos
                + ", decodeDurationNanos=" + decodeDurationNanos
                + ", runtimeDurationNanos=" + runtimeDurationNanos
                + ", encodeDurationNanos=" + encodeDurationNanos
                + ", groupCount=" + groupCount
                + ", candidateCount=" + candidateCount
                + ", offlineRowCount=" + offlineRowCount
                + ", sourceSequenceCount=" + sourceSequenceCount
                + ", sourceSequenceElementCount=" + sourceSequenceElementCount
                + ", maxSourceSequenceLength=" + maxSourceSequenceLength
                + ", physicalNodeCount=" + physicalNodeCount
                + ", logicalNodeCount=" + logicalNodeCount
                + ", fusedPhysicalNodeCount=" + fusedPhysicalNodeCount
                + ", cacheStats=" + cacheStats
                + ", nodes=" + nodes + "]";
    }
}
