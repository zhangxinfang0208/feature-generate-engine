package com.example.featuredag.runtime;

import com.example.featuredag.operator.BatchDomain;
import com.example.featuredag.operator.PositionReuseStats;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

/**
 * 物理节点运行状态（运行时观测）：NOT_STARTED → RUNNING → SUCCESS/FAILED 的状态机，
 * 记录耗时、缓存命中、去重计数等诊断信息，随 ExecutionResult 返回。
 */
public final class RuntimeNodeState {
    private final String physicalNodeId;
    private ExecutionStatus status = ExecutionStatus.NOT_STARTED;
    private ValueHandle resultHandle;
    private boolean cacheHit;
    private String cacheSource;
    private long durationNanos;
    private long allocatedBytes;
    private int dedupInputCount;
    private int uniqueInputCount;
    private PositionReuseStats positionReuseStats;
    private Throwable error;
    private boolean fallbackUsed;
    private int operatorFailureCount;
    private int fallbackCount;
    private OperatorInvocationKind operatorInvocationKind;
    private BatchDomain batchDomain;
    private int batchRowCount;
    private final EnumMap<CacheKind, MutableCacheStats> cacheStats =
            new EnumMap<>(CacheKind.class);

    public RuntimeNodeState(String physicalNodeId) {
        this.physicalNodeId = physicalNodeId;
    }

    public String physicalNodeId() { return physicalNodeId; }
    public ExecutionStatus status() { return status; }
    public ValueHandle resultHandle() { return resultHandle; }
    public boolean cacheHit() { return cacheHit; }
    public String cacheSource() { return cacheSource; }
    public long durationNanos() { return durationNanos; }
    public long allocatedBytes() { return allocatedBytes; }
    public int dedupInputCount() { return dedupInputCount; }
    public int uniqueInputCount() { return uniqueInputCount; }
    public Throwable error() { return error; }
    public boolean fallbackUsed() { return fallbackUsed; }
    public int operatorFailureCount() { return operatorFailureCount; }
    public int fallbackCount() { return fallbackCount; }
    public OperatorInvocationKind operatorInvocationKind() { return operatorInvocationKind; }
    public BatchDomain batchDomain() { return batchDomain; }
    public int batchRowCount() { return batchRowCount; }
    public Map<CacheKind, CacheStats> cacheStats() {
        if (cacheStats.isEmpty()) return Collections.emptyMap();
        EnumMap<CacheKind, CacheStats> result = new EnumMap<>(CacheKind.class);
        for (Map.Entry<CacheKind, MutableCacheStats> entry : cacheStats.entrySet()) {
            result.put(entry.getKey(), entry.getValue().snapshot());
        }
        return Collections.unmodifiableMap(result);
    }

    void markRunning() { this.status = ExecutionStatus.RUNNING; }
    void releaseResult() { this.resultHandle = null; }
    void markSuccess(ValueHandle result, long durationNanos) {
        this.status = ExecutionStatus.SUCCESS;
        this.resultHandle = result;
        this.durationNanos = durationNanos;
    }
    void markFailure(Throwable error, long durationNanos) {
        this.status = ExecutionStatus.FAILED;
        this.error = error;
        this.durationNanos = durationNanos;
    }
    void recordCacheLookup(CacheKind kind, boolean hit) {
        cacheStats.computeIfAbsent(kind, ignored -> new MutableCacheStats()).recordLookup(hit);
        if (hit) {
            this.cacheHit = true;
            switch (kind) {
                case SEQUENCE_INDEX: this.cacheSource = "REQUEST_INDEX"; break;
                case SEQUENCE_COUNT: this.cacheSource = "SEQUENCE_COUNT"; break;
                case TIME_BUCKET:
                case STANDALONE_POSITION:
                case ELEMENT_WISE: this.cacheSource = kind.name(); break;
                default: throw new AssertionError(kind);
            }
        }
    }
    void recordCachePut(CacheKind kind) {
        cacheStats.computeIfAbsent(kind, ignored -> new MutableCacheStats()).recordPut();
    }
    void setAllocatedBytes(long value) { this.allocatedBytes = value; }
    void setDedupCounts(int inputCount, int uniqueCount) {
        this.dedupInputCount = inputCount;
        this.uniqueInputCount = uniqueCount;
    }
    PositionReuseStats positionReuseStats() { return positionReuseStats; }

    void recordPositions(PositionReuseStats stats) {
        positionReuseStats = stats;
        if (stats.rowHits() > 0) {
            cacheHit = true;
            cacheSource = "BATCH_ROW";
        }
        setDedupCounts((int) Math.min(Integer.MAX_VALUE, stats.visits()),
                (int) Math.min(Integer.MAX_VALUE, stats.computed()));
        if (stats.tables() == 0) return;
        CacheKind kind = CacheKind.STANDALONE_POSITION;
        cacheStats.computeIfAbsent(kind, ignored -> new MutableCacheStats()).addPositions(stats);
        if (stats.hits() > 0) {
            cacheHit = true;
            cacheSource = kind.name();
        }
    }
    void setFallbackUsed(boolean value) { this.fallbackUsed = value; }
    void addOperatorFailures(int count) {
        if (count < 0) throw new IllegalArgumentException("Operator failure count must not be negative");
        this.operatorFailureCount += count;
    }
    void addFallbacks(int count) {
        if (count < 0) throw new IllegalArgumentException("Fallback count must not be negative");
        this.fallbackCount += count;
    }
    void recordOperatorInvocation(
            OperatorInvocationKind invocationKind,
            BatchDomain domain,
            int rowCount) {
        if (rowCount < 0) throw new IllegalArgumentException("Batch row count must not be negative");
        if (invocationKind.isBatch()) {
            if (domain == null) throw new IllegalArgumentException("Batch invocation requires a domain");
        } else if (domain != null || rowCount != 0) {
            throw new IllegalArgumentException(
                    "Non-Batch invocation must not contain Batch diagnostics");
        }
        this.operatorInvocationKind = invocationKind;
        this.batchDomain = domain;
        this.batchRowCount = rowCount;
    }
    void setBatchRowCount(int rowCount) {
        if (operatorInvocationKind == null || !operatorInvocationKind.isBatch()) {
            throw new IllegalStateException("Cannot record Batch rows for a non-Batch invocation");
        }
        if (rowCount < 0) throw new IllegalArgumentException("Batch row count must not be negative");
        this.batchRowCount = rowCount;
    }

    RuntimeNodeState snapshot() {
        RuntimeNodeState copy = new RuntimeNodeState(physicalNodeId);
        copy.status = status;
        copy.resultHandle = resultHandle;
        copy.cacheHit = cacheHit;
        copy.cacheSource = cacheSource;
        copy.durationNanos = durationNanos;
        copy.allocatedBytes = allocatedBytes;
        copy.dedupInputCount = dedupInputCount;
        copy.uniqueInputCount = uniqueInputCount;
        copy.positionReuseStats = positionReuseStats;
        copy.error = error;
        copy.fallbackUsed = fallbackUsed;
        copy.operatorFailureCount = operatorFailureCount;
        copy.fallbackCount = fallbackCount;
        copy.operatorInvocationKind = operatorInvocationKind;
        copy.batchDomain = batchDomain;
        copy.batchRowCount = batchRowCount;
        for (Map.Entry<CacheKind, MutableCacheStats> entry : cacheStats.entrySet()) {
            copy.cacheStats.put(entry.getKey(), entry.getValue().copy());
        }
        return copy;
    }
}
