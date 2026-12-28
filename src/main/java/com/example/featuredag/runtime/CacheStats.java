package com.example.featuredag.runtime;

import java.beans.ConstructorProperties;
import java.util.Objects;

/** 单一缓存类别在一次执行内的不可变统计快照。 */
public final class CacheStats {
    private final long lookups;
    private final long hits;
    private final long misses;
    private final long puts;

    @ConstructorProperties({"lookups", "hits", "misses", "puts"})
    public CacheStats(
            long lookups,
            long hits,
            long misses,
            long puts) {
        if (lookups < 0 || hits < 0 || misses < 0 || puts < 0) {
            throw new IllegalArgumentException("Cache counters must not be negative");
        }
        if (hits + misses != lookups) {
            throw new IllegalArgumentException("Cache hits and misses must equal lookups");
        }
        this.lookups = lookups;
        this.hits = hits;
        this.misses = misses;
        this.puts = puts;
    }

    public long lookups() {
        return lookups;
    }

    public long hits() {
        return hits;
    }

    public long misses() {
        return misses;
    }

    public long puts() {
        return puts;
    }

    // JavaBean getters preserve default Jackson serialization parity with the original Java record.
    public long getLookups() { return lookups; }
    public long getHits() { return hits; }
    public long getMisses() { return misses; }
    public long getPuts() { return puts; }

    public double hitRate() {
        return lookups == 0 ? 0.0 : (double) hits / lookups;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof CacheStats)) return false;
        CacheStats other = (CacheStats) obj;
        return lookups == other.lookups
                && hits == other.hits
                && misses == other.misses
                && puts == other.puts;
    }

    @Override
    public int hashCode() {
        return Objects.hash(lookups, hits, misses, puts);
    }

    @Override
    public String toString() {
        return "CacheStats[lookups=" + lookups
                + ", hits=" + hits
                + ", misses=" + misses
                + ", puts=" + puts + "]";
    }
}
