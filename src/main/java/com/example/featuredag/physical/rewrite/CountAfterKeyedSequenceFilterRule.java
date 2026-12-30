package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.logical.FeatureOutputNode;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.logical.NodeInput;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.logical.SourceNode;
import com.example.featuredag.operator.KeyedSequenceFilterSemantic;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceCardinalitySemantic;
import com.example.featuredag.physical.CachePolicy;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.ExecutionMode;
import com.example.featuredag.physical.ExecutionStage;
import com.example.featuredag.physical.MaterializationPolicy;
import com.example.featuredag.physical.PhysicalExecutorIds;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/** 把“序列基数聚合(按 key 过滤事件序列)”改写为通用按 key 索引计数执行器。 */
public final class CountAfterKeyedSequenceFilterRule implements PhysicalRewriteRule {
    public static final String RULE_ID = "count-after-keyed-sequence-filter";

    @Override public String ruleId() { return RULE_ID; }
    @Override public int priority() { return 100; }

    @Override
    public Optional<PhysicalRewrite> match(
            OptimizedLogicalPlan optimized,
            String rootNodeId,
            ExecutionEnvironment environment,
            OperatorRegistry operatorRegistry) {
        // 此优化利用同一请求事件序列服务多个候选 key，仅在线候选批场景才有预期收益。
        if (environment != ExecutionEnvironment.ONLINE) return Optional.empty();

        LogicalDag dag = optimized.dag();
        LogicalNode root = dag.node(rootNodeId);
        if (!(root instanceof OperatorNode)) return Optional.empty();
        OperatorNode aggregate = (OperatorNode) root;

        // C10：通过算子声明的语义识别“序列基数”，并保守要求精确单参和 INT 标量输出，
        // 避免静默丢弃额外参数或改写非计数组合。
        SequenceCardinalitySemantic cardinality = operatorRegistry
                .semantic(aggregate.operatorName(), SequenceCardinalitySemantic.class)
                .orElse(null);
        if (cardinality == null
                || aggregate.inputs().size() != 1
                || cardinality.sequenceInputIndex() != 0
                || aggregate.outputType() != DataType.INT
                || aggregate.valueShape() != ValueShape.SCALAR) {
            return Optional.empty();
        }

        // 仅允许直接消费过滤算子；禁止吞掉中间 FeatureOutputNode，避免破坏中间特征的 dft 或无 dft 失败边界。
        LogicalNode aggregateInput = dag.node(aggregate.inputs().get(0).nodeId());
        if (!(aggregateInput instanceof OperatorNode)) return Optional.empty();
        OperatorNode filter = (OperatorNode) aggregateInput;

        KeyedSequenceFilterSemantic filterSemantic = operatorRegistry
                .semantic(filter.operatorName(), KeyedSequenceFilterSemantic.class)
                .orElse(null);
        if (filterSemantic == null
                || filter.inputs().size() != 2
                || filterSemantic.sequenceInputIndex() >= 2
                || filterSemantic.keyInputIndex() >= 2
                || filter.outputType() != DataType.EVENT_SEQUENCE
                || filter.valueShape() != ValueShape.SEQUENCE) {
            return Optional.empty();
        }

        if (!optimized.metadata().node(aggregate.nodeId()).cacheEligible()
                || !optimized.metadata().node(filter.nodeId()).cacheEligible()) {
            return Optional.empty();
        }
        // C9：共享节点或根节点不能被融合吞掉，否则其他输出路径将失去独立物理槽。
        if (!safeToConsume(optimized, filter.nodeId())) return Optional.empty();

        NodeInput sequenceInput = filter.inputs().get(filterSemantic.sequenceInputIndex());
        NodeInput keyInput = filter.inputs().get(filterSemantic.keyInputIndex());
        // key 必须随 ITEM 变化，才能把该模式安排到候选批阶段；请求级 key 不需要此专用路径。
        if (!dag.node(keyInput.nodeId()).entityScopes().contains(EntityScope.ITEM)) {
            return Optional.empty();
        }
        // 序列必须是请求级共享且无默认值的真实 EVENT_SEQUENCE（源或受支持的过滤视图），
        // 避免把普通列表序列、非事件类型或带非法列表默认值的源/边界送入仅接受 SequenceValue 的执行器。
        LogicalNode sequenceNode = dag.node(sequenceInput.nodeId());
        if (!isSupportedEventSequenceInput(dag, sequenceNode, operatorRegistry)) {
            return Optional.empty();
        }

        // C9/C10：融合只暴露序列和候选 key 两个外部输入，并完整记录被消费的逻辑节点。
        List<String> consumedNodeIds = Arrays.asList(filter.nodeId(), aggregate.nodeId());

        // 成本收益门随 estimatedCost 一并移除；该规则一期作为预留扩展点，收益按固定值参与排序
        return Optional.of(new PhysicalRewrite(
                RULE_ID,
                priority(),
                1L,
                aggregate.nodeId(),
                consumedNodeIds,
                Arrays.asList(sequenceInput.nodeId(), keyInput.nodeId()),
                PhysicalExecutorIds.SEQUENCE_KEY_COUNT,
                ExecutionStage.CANDIDATE_BATCH,
                ExecutionMode.CANDIDATE_KEY,
                CachePolicy.CANDIDATE_KEY,
                MaterializationPolicy.LAZY,
                true,
                Collections.<String, Object>singletonMap(
                        "keyDomain", filterSemantic.keyDomain().value())));
    }

    private static boolean isSupportedEventSequenceInput(
            LogicalDag dag,
            LogicalNode node,
            OperatorRegistry operatorRegistry) {
        LogicalNode current = node;
        while (true) {
            if (current.outputType() != DataType.EVENT_SEQUENCE
                    || current.valueShape() != ValueShape.SEQUENCE
                    || current.entityScopes().contains(EntityScope.ITEM)) {
                return false;
            }
            if (current instanceof SourceNode) {
                return ((SourceNode) current).defaultValue() == null;
            }
            if (current instanceof FeatureOutputNode) {
                FeatureOutputNode output = (FeatureOutputNode) current;
                if (output.defaultValue() != null) return false;
                current = dag.node(output.producerNodeId());
                continue;
            }
            if (current instanceof OperatorNode) {
                OperatorNode operator = (OperatorNode) current;
                KeyedSequenceFilterSemantic filterSemantic = operatorRegistry
                        .semantic(operator.operatorName(), KeyedSequenceFilterSemantic.class)
                        .orElse(null);
                if (filterSemantic == null
                        || operator.inputs().size() != 2
                        || filterSemantic.sequenceInputIndex() >= 2
                        || filterSemantic.keyInputIndex() >= 2) {
                    return false;
                }
                current = dag.node(
                        operator.inputs().get(filterSemantic.sequenceInputIndex()).nodeId());
                continue;
            }
            return false;
        }
    }

    private static boolean safeToConsume(OptimizedLogicalPlan optimized, String nodeId) {
        // 非根且只有一个消费者，才能保证融合后不会切断其他输出或共享分支（C9）。
        return !optimized.dag().rootNodeIds().contains(nodeId)
                && optimized.metadata().node(nodeId).referenceCount() == 1;
    }
}
