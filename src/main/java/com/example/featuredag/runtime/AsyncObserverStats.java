package com.example.featuredag.runtime;

import java.beans.ConstructorProperties;
import java.util.Objects;

/** 有界异步观察器的运行状态，用于监控积压、丢弃和下游导出失败。 */
public final class AsyncObserverStats {
    private final long accepted;
    private final long dropped;
    private final long exported;
    private final long exportFailures;
    private final int pending;

    @ConstructorProperties({"accepted", "dropped", "exported", "exportFailures", "pending"})
    public AsyncObserverStats(
            long accepted,
            long dropped,
            long exported,
            long exportFailures,
            int pending) {
        if (accepted < 0 || dropped < 0 || exported < 0 || exportFailures < 0 || pending < 0) {
            throw new IllegalArgumentException("Async observer counters must not be negative");
        }
        this.accepted = accepted;
        this.dropped = dropped;
        this.exported = exported;
        this.exportFailures = exportFailures;
        this.pending = pending;
    }

    public long accepted() {
        return accepted;
    }

    public long dropped() {
        return dropped;
    }

    public long exported() {
        return exported;
    }

    public long exportFailures() {
        return exportFailures;
    }

    public int pending() {
        return pending;
    }

    // JavaBean getters preserve default Jackson serialization parity with the original Java record.
    public long getAccepted() { return accepted; }
    public long getDropped() { return dropped; }
    public long getExported() { return exported; }
    public long getExportFailures() { return exportFailures; }
    public int getPending() { return pending; }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof AsyncObserverStats)) return false;
        AsyncObserverStats other = (AsyncObserverStats) obj;
        return accepted == other.accepted
                && dropped == other.dropped
                && exported == other.exported
                && exportFailures == other.exportFailures
                && pending == other.pending;
    }

    @Override
    public int hashCode() {
        return Objects.hash(accepted, dropped, exported, exportFailures, pending);
    }

    @Override
    public String toString() {
        return "AsyncObserverStats[accepted=" + accepted
                + ", dropped=" + dropped
                + ", exported=" + exported
                + ", exportFailures=" + exportFailures
                + ", pending=" + pending + "]";
    }
}
