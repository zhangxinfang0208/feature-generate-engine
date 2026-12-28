package com.example.featuredag.planning;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * 规划事实载体（C8）：每个逻辑节点一份只读的优化元数据，
 * 由 LogicalDagOptimizer 计算、PhysicalPlanner 消费，生命周期独立于逻辑 DAG。
 */
public final class NodePlanningMetadata {
    private final int referenceCount;
    private final Set<String> reachableRootNodeIds;
    private final boolean cacheEligible;
    private final long estimatedSizeBytes;
    private final boolean failureRecoveryRequired;

    public NodePlanningMetadata(
            int referenceCount,
            Set<String> reachableRootNodeIds,
            boolean cacheEligible,
            long estimatedSizeBytes,
            boolean failureRecoveryRequired) {
        this.referenceCount = referenceCount;
        this.reachableRootNodeIds = Collections.unmodifiableSet(new LinkedHashSet<>(reachableRootNodeIds));
        this.cacheEligible = cacheEligible;
        this.estimatedSizeBytes = estimatedSizeBytes;
        this.failureRecoveryRequired = failureRecoveryRequired;
    }

    public int referenceCount() { return referenceCount; }
    public Set<String> reachableRootNodeIds() { return reachableRootNodeIds; }
    public boolean cacheEligible() { return cacheEligible; }
    public long estimatedSizeBytes() { return estimatedSizeBytes; }
    public boolean failureRecoveryRequired() { return failureRecoveryRequired; }

    public int getReferenceCount() { return referenceCount; }
    public Set<String> getReachableRootNodeIds() { return reachableRootNodeIds; }
    public boolean isCacheEligible() { return cacheEligible; }
    public long getEstimatedSizeBytes() { return estimatedSizeBytes; }
    public boolean isFailureRecoveryRequired() { return failureRecoveryRequired; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof NodePlanningMetadata)) return false;
        NodePlanningMetadata that = (NodePlanningMetadata) o;
        return referenceCount == that.referenceCount
                && cacheEligible == that.cacheEligible
                && estimatedSizeBytes == that.estimatedSizeBytes
                && failureRecoveryRequired == that.failureRecoveryRequired
                && Objects.equals(reachableRootNodeIds, that.reachableRootNodeIds);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                referenceCount,
                reachableRootNodeIds,
                cacheEligible,
                estimatedSizeBytes,
                failureRecoveryRequired);
    }

    @Override
    public String toString() {
        return "NodePlanningMetadata[referenceCount=" + referenceCount
                + ", reachableRootNodeIds=" + reachableRootNodeIds
                + ", cacheEligible=" + cacheEligible
                + ", estimatedSizeBytes=" + estimatedSizeBytes
                + ", failureRecoveryRequired=" + failureRecoveryRequired
                + "]";
    }
}
