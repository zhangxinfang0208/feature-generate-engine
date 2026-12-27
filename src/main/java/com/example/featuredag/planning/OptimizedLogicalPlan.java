package com.example.featuredag.planning;

import com.example.featuredag.logical.LogicalDag;

import java.util.Objects;

/**
 * 优化后的逻辑计划（C8）：逻辑 DAG 与其规划元数据的只读绑定，
 * 是规划层交给物理层的输入。
 */
public final class OptimizedLogicalPlan {
    private final LogicalDag dag;
    private final PlannerMetadata metadata;

    public OptimizedLogicalPlan(LogicalDag dag, PlannerMetadata metadata) {
        this.dag = Objects.requireNonNull(dag, "dag");
        this.metadata = Objects.requireNonNull(metadata, "metadata");
    }

    public LogicalDag dag() { return dag; }
    public PlannerMetadata metadata() { return metadata; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof OptimizedLogicalPlan)) return false;
        OptimizedLogicalPlan that = (OptimizedLogicalPlan) o;
        return Objects.equals(dag, that.dag)
                && Objects.equals(metadata, that.metadata);
    }

    @Override
    public int hashCode() {
        return Objects.hash(dag, metadata);
    }

    @Override
    public String toString() {
        return "OptimizedLogicalPlan[dag=" + dag + ", metadata=" + metadata + "]";
    }
}
