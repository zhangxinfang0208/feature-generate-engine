package com.example.featuredag.physical.rewrite;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** 物理改写规则注册表；按优先级、收益和拓扑序确定性选择互不重叠的改写。 */
public final class PhysicalRewriteRegistry {
    private static final class Registration {
        private final String id;
        private final PhysicalRewriteRule rule;
        private final String executorId;

        private Registration(String id, PhysicalRewriteRule rule, String executorId) {
            this.id = id;
            this.rule = rule;
            this.executorId = executorId;
        }

        public String id() { return id; }
        public PhysicalRewriteRule rule() { return rule; }
        public String executorId() { return executorId; }

        // C9/C10：仲裁前检查扩展的归属，避免错误路由到同一引擎中其他扩展的执行器。
        void validate(String nodeId, PhysicalRewrite rewrite) {
            if (executorId == null) return;
            if (!executorId.equals(rewrite.executorId())) {
                throw new IllegalArgumentException("Fusion rule " + id + " expected executor "
                        + executorId + ", got " + rewrite.executorId());
            }
            if (!id.equals(rewrite.ruleId()) || !nodeId.equals(rewrite.rootNodeId())
                    || rule.priority() != rewrite.priority()) {
                throw new IllegalArgumentException("Inconsistent rewrite for rule " + id + " at node " + nodeId);
            }
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Registration)) return false;
            Registration that = (Registration) o;
            return Objects.equals(id, that.id)
                    && Objects.equals(rule, that.rule)
                    && Objects.equals(executorId, that.executorId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(id, rule, executorId);
        }

        @Override
        public String toString() {
            return "Registration[id=" + id + ", rule=" + rule + ", executorId=" + executorId + "]";
        }
    }

    private final Map<String, Registration> rules = new LinkedHashMap<>();

    public PhysicalRewriteRegistry register(PhysicalRewriteRule rule) {
        return register(rule, null);
    }

    /** C8：扩展绑定执行器 ID。低层单独注册规则时允许由规则选择执行器。 */
    public PhysicalRewriteRegistry register(PhysicalRewriteRule rule, String executorId) {
        Objects.requireNonNull(rule, "rule");
        String id = Objects.requireNonNull(rule.ruleId(), "ruleId");
        if (Jdk8Compat.isBlank(id)) throw new IllegalArgumentException("ruleId must not be blank");
        // ruleId 是计划配置和诊断中的稳定标识，重复注册通常意味着装配错误。
        Registration previous = rules.putIfAbsent(id, new Registration(id, rule, executorId));
        if (previous != null) {
            throw new IllegalArgumentException("Physical rewrite rule already registered: " + id);
        }
        return this;
    }

    public Map<String, PhysicalRewrite> select(
            OptimizedLogicalPlan optimized,
            ExecutionEnvironment environment,
            OperatorRegistry operatorRegistry) {
        // C8：未装配融合规则时直接保留原图，省去拓扑索引和候选收集。
        if (rules.isEmpty()) return Jdk8Compat.<String, PhysicalRewrite>mapOf();
        Map<String, Integer> topologicalIndex = new LinkedHashMap<>();
        for (int index = 0; index < optimized.dag().topologicalOrder().size(); index++) {
            topologicalIndex.put(optimized.dag().topologicalOrder().get(index), index);
        }

        List<PhysicalRewrite> candidates = new ArrayList<>();
        // 每条规则都可从任意拓扑节点尝试匹配；规则本身负责验证模式、环境和融合安全条件。
        for (String nodeId : optimized.dag().topologicalOrder()) {
            for (Registration registration : rules.values()) {
                Optional<PhysicalRewrite> match =
                        registration.rule().match(optimized, nodeId, environment, operatorRegistry);
                if (!match.isPresent()) continue;
                PhysicalRewrite rewrite = match.get();
                registration.validate(nodeId, rewrite);
                candidates.add(rewrite);
            }
        }
        // C8/C9：先按优先级和收益择优，再用拓扑位置与规则 ID 消除遍历顺序带来的不确定性。
        candidates.sort(Comparator
                .<PhysicalRewrite>comparingInt(PhysicalRewrite::priority).reversed()
                .thenComparing(Comparator.<PhysicalRewrite>comparingLong(PhysicalRewrite::estimatedBenefit).reversed())
                .thenComparingInt(rewrite -> topologicalIndex.get(rewrite.rootNodeId()))
                .thenComparing(PhysicalRewrite::ruleId));

        Set<String> consumed = new LinkedHashSet<>();
        List<PhysicalRewrite> accepted = new ArrayList<>();
        for (PhysicalRewrite candidate : candidates) {
            boolean recoveryRequired = candidate.consumedNodeIds().stream()
                    .anyMatch(nodeId -> optimized.metadata().node(nodeId)
                            .failureRecoveryRequired());
            if (recoveryRequired && !candidate.failureRecoverySupported()) continue;
            // C9：一个逻辑节点最多属于一个融合结果，避免两个物理节点重复消费同一子图。
            if (candidate.consumedNodeIds().stream().anyMatch(consumed::contains)) continue;
            accepted.add(candidate);
            consumed.addAll(candidate.consumedNodeIds());
        }
        accepted.sort(Comparator.<PhysicalRewrite>comparingInt(rewrite -> topologicalIndex.get(rewrite.rootNodeId())));

        // 以融合根索引，PhysicalPlanner 遍历到根时即可原位生成专用物理节点。
        Map<String, PhysicalRewrite> result = new LinkedHashMap<>();
        for (PhysicalRewrite rewrite : accepted) result.put(rewrite.rootNodeId(), rewrite);
        return Jdk8Compat.<String, PhysicalRewrite>copyOfMap(result);
    }

    /**
     * 标准注册表默认不注册任何改写规则；融合优化按需显式开启。
     * 保留的启用口子：{@code new PhysicalRewriteRegistry().register(new CountAfterKeyedSequenceFilterRule())}
     * 后经 PhysicalPlanner 的 (operators, rewriteRegistry) 构造器传入。
     */
    public static PhysicalRewriteRegistry standard() {
        return new PhysicalRewriteRegistry();
    }
}
