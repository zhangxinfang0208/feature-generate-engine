package com.example.featuredag.runtime;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.operator.PositionReuseStats;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 单次 ExecutionContext 内的可观测缓存。
 * 缓存值仍保持请求隔离，同时统一记录 lookup/hit/miss/put，避免执行器各自维护计数。
 */
public final class RuntimeCache {
    private final Map<Object, Object> values = new LinkedHashMap<>();
    private final EnumMap<CacheKind, MutableCacheStats> stats = new EnumMap<>(CacheKind.class);

    public CacheLookup lookup(
            CacheKind kind,
            Object key,
            RuntimeNodeState nodeState) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(nodeState, "nodeState");
        // put() 禁止写入 null 值，因此命中的缓存值必然非 null：一次 get() 即可同时判定命中与取值，
        // 不必再额外 containsKey 探查一次同一个 key。
        Object value = values.get(key);
        boolean hit = value != null;
        mutableStats(kind).recordLookup(hit);
        nodeState.recordCacheLookup(kind, hit);
        return new CacheLookup(hit, value);
    }

    public void put(
            CacheKind kind,
            Object key,
            Object value,
            RuntimeNodeState nodeState) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        Objects.requireNonNull(nodeState, "nodeState");
        // 所有缓存类别共享请求级存储，但 key 自身携带节点、域、序列视图和变化输入以隔离语义。
        values.put(key, value);
        mutableStats(kind).recordPut();
        nodeState.recordCachePut(kind);
    }

    /** 仅汇总批内统计，位置表始终留在算子调用内。 */
    void recordPositions(PositionReuseStats counts, RuntimeNodeState state) {
        if (counts.tables() > 0) mutableStats(CacheKind.STANDALONE_POSITION).addPositions(counts);
        state.recordPositions(counts);
    }

    public int size() {
        return values.size();
    }

    public Map<CacheKind, CacheStats> snapshot() {
        // 执行结束时才冻结统计，避免对外暴露内部可变计数器。
        if (stats.isEmpty()) return Jdk8Compat.<CacheKind, CacheStats>mapOf();
        EnumMap<CacheKind, CacheStats> result = new EnumMap<CacheKind, CacheStats>(CacheKind.class);
        for (Map.Entry<CacheKind, MutableCacheStats> entry : stats.entrySet()) {
            result.put(entry.getKey(), entry.getValue().snapshot());
        }
        return Collections.unmodifiableMap(result);
    }

    /** 兼容旧的诊断入口；核心执行器必须通过 lookup/put 才能产生准确统计。 */
    Map<Object, Object> valuesView() {
        return values;
    }

    private MutableCacheStats mutableStats(CacheKind kind) {
        return stats.computeIfAbsent(kind, ignored -> new MutableCacheStats());
    }

    public static final class CacheLookup {
        private final boolean hit;
        private final Object value;

        public CacheLookup(boolean hit, Object value) {
            this.hit = hit;
            this.value = value;
        }

        public boolean hit() {
            return hit;
        }

        public Object value() {
            return value;
        }

        public boolean isHit() { return hit; }
        public Object getValue() { return value; }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof CacheLookup)) return false;
            CacheLookup other = (CacheLookup) obj;
            return hit == other.hit && Objects.equals(value, other.value);
        }

        @Override
        public int hashCode() {
            return Objects.hash(hit, value);
        }

        @Override
        public String toString() {
            return "CacheLookup[hit=" + hit + ", value=" + value + "]";
        }
    }
}
