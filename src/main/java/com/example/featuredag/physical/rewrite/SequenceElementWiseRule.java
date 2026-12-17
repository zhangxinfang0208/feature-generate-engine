package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.logical.LiteralNode;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.ArgumentRole;
import com.example.featuredag.operator.ComputationGranularity;
import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.operator.builtin.TimeBucketKernel;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/** C8/C9：从输出沿唯一的序列参数回溯到切片，保留共享输入、下标和所有对外可见的中间节点。 */
public final class SequenceElementWiseRule implements PhysicalRewriteRule {
    @Override public String ruleId() { return "sequence-element-wise"; }
    @Override public int priority() { return 175; }

    @Override public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String id,
            ExecutionEnvironment environment, OperatorRegistry operators) {
        if (environment != ExecutionEnvironment.ONLINE) return Optional.empty();
        return collect(plan, id, operators, this, null);
    }

    @SuppressWarnings("deprecation") // 兼容仍覆盖 supportsElementWiseInput 的外部扩展。
    static Optional<PhysicalRewrite> collect(OptimizedLogicalPlan plan, String id,
            OperatorRegistry operators, PhysicalRewriteRule rule, TimeBucketKernel fastPath) {
        LogicalNode root = plan.dag().node(id);
        LogicalNode current = root;
        List<ElementWisePlan.Stage> stages = new ArrayList<ElementWisePlan.Stage>();
        List<String> consumed = new ArrayList<String>();
        while (current instanceof OperatorNode && current.valueShape() == ValueShape.SEQUENCE
                && current.entityScopes().contains(EntityScope.ITEM)
                && (current == root || SequenceMatchSupport.exclusive(plan, current))
                && plan.metadata().node(current.nodeId()).cacheEligible()) {
            OperatorNode op = (OperatorNode) current;
            if (!op.operatorParams().isEmpty() || op.outputType() == DataType.EVENT_SEQUENCE) break;
            OperatorDefinition definition = operators.require(op.operatorName());
            consumed.add(op.nodeId());
            if (definition.granularity() == ComputationGranularity.GATHER && !stages.isEmpty()
                    && SequenceMatchSupport.matchesSemantic(plan, operators, op,
                            SequenceMatchSemantic.SLICE, 2, ValueShape.SEQUENCE)) {
                LogicalNode source = input(plan, op, 0);
                LogicalNode positions = input(plan, op, 1);
                if (source.entityScopes().contains(EntityScope.ITEM) || source.valueShape() != ValueShape.SEQUENCE
                        || source.outputType() == DataType.EVENT_SEQUENCE || positions.outputType() != DataType.INT
                        || positions.valueShape() != ValueShape.SEQUENCE
                        || !positions.entityScopes().contains(EntityScope.ITEM)) break;
                Collections.reverse(stages);
                Collections.reverse(consumed);
                // 槽 0 是唯一变化的筛选下标，其余槽按执行顺序和参数原序参与缓存键。
                List<String> inputs = new ArrayList<String>();
                inputs.add(positions.nodeId());
                inputs.add(source.nodeId());
                for (int i = 0; i < stages.size(); i++) {
                    LogicalNode step = plan.dag().node(consumed.get(i + 1));
                    for (int j = 0; j < step.inputs().size(); j++) {
                        if (j != stages.get(i).sequenceArgument()) inputs.add(step.inputs().get(j).nodeId());
                    }
                }
                ElementWisePlan spec = new ElementWisePlan(op.operatorName(), stages, inputs.size(), fastPath);
                return Optional.of(spec.rewrite(rule, (OperatorNode) root, consumed, inputs));
            }
            if (definition.granularity() != ComputationGranularity.ELEMENT_WISE) break;
            int sequence = sequenceArgument(plan, op, definition);
            if (sequence < 0 || !definition.supportsElementWiseInput(sequence)) break;
            stages.add(new ElementWisePlan.Stage(definition, op.outputType(), sequence, op.inputs().size()));
            current = input(plan, op, sequence);
        }
        return Optional.empty();
    }

    private static int sequenceArgument(OptimizedLogicalPlan plan, OperatorNode op, OperatorDefinition definition) {
        int sequence = -1;
        for (int i = 0; i < op.inputs().size(); i++) {
            LogicalNode arg = input(plan, op, i);
            if (arg.valueShape() == ValueShape.SEQUENCE) {
                if (arg.outputType() == DataType.EVENT_SEQUENCE) return -1;
                ArgumentRole role = definition.argumentRole(i);
                if (role == ArgumentRole.SHARED) {
                    // 共享序列整体参与键，不能展开、丢弃或跨 ITEM 借用。
                    if (arg.entityScopes().contains(EntityScope.ITEM)) return -1;
                    continue;
                }
                if (role != ArgumentRole.ELEMENT || sequence >= 0
                        || !arg.entityScopes().contains(EntityScope.ITEM)) return -1;
                sequence = i;
            } else if (arg.entityScopes().contains(EntityScope.ITEM)
                    || (arg.valueShape() != ValueShape.SCALAR
                        && !(arg instanceof LiteralNode && arg.valueShape() == ValueShape.OBJECT))) {
                return -1;
            }
        }
        return sequence;
    }

    private static LogicalNode input(OptimizedLogicalPlan plan, LogicalNode op, int index) {
        return plan.dag().node(op.inputs().get(index).nodeId());
    }
}
