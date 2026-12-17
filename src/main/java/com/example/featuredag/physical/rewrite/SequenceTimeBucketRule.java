package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.logical.LiteralNode;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.operator.builtin.TimeBucketKernel;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/** 只消费独占的切片、时间差、加法、对数、转换。查找和交集仍可供其他特征完整读取。 */
public final class SequenceTimeBucketRule implements PhysicalRewriteRule {
    @Override public String ruleId() { return "sequence-time-bucket"; }
    @Override public int priority() { return 200; }

    @Override
    public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String id,
            ExecutionEnvironment environment, OperatorRegistry operators) {
        if (environment != ExecutionEnvironment.ONLINE) return Optional.empty();
        LogicalDag dag = plan.dag();
        LogicalNode cast = dag.node(id);
        if (!matches(plan, operators, cast, SequenceMatchSemantic.TO_BIGINT, 1)
                || cast.outputType() != DataType.BIGINT) return Optional.empty();
        LogicalNode log = input(dag, cast, 0);
        if (!part(plan, operators, log, SequenceMatchSemantic.LOG_BASE, 3)) return Optional.empty();
        LogicalNode add = input(dag, log, 0);
        if (!part(plan, operators, add, SequenceMatchSemantic.ADD, 2)) return Optional.empty();
        LogicalNode delta = input(dag, add, 0);
        int arity = delta.inputs().size();
        if ((arity != 2 && arity != 3) || !part(plan, operators, delta, SequenceMatchSemantic.DELTA, arity)) {
            return Optional.empty();
        }
        LogicalNode slice = input(dag, delta, 0);
        if (!part(plan, operators, slice, SequenceMatchSemantic.SLICE, 2)) return Optional.empty();
        LogicalNode times = input(dag, slice, 0);
        LogicalNode positions = input(dag, slice, 1);
        LogicalNode clock = input(dag, delta, 1);
        if (times.entityScopes().contains(EntityScope.ITEM) || clock.entityScopes().contains(EntityScope.ITEM)
                || !times.outputType().isNumeric() || !clock.outputType().isNumeric()
                || times.valueShape() != ValueShape.SEQUENCE || clock.valueShape() != ValueShape.SCALAR
                || !positions.entityScopes().contains(EntityScope.ITEM)
                || !(SequenceMatchSupport.matches(plan, operators, positions, SequenceMatchSemantic.POSITIONS,
                        2, ValueShape.SEQUENCE) || PositionIntersectionSupport.match(plan, operators, positions).isPresent())) {
            return Optional.empty();
        }
        LogicalNode increment = input(dag, add, 1);
        LogicalNode base = input(dag, log, 1);
        LogicalNode upper = input(dag, log, 2);
        if (!number(increment) || !number(base) || !number(upper)) return Optional.empty();

        // 首槽是候选下标；其余输入全是请求内不变的槽，作为不同筛选链共享结果的依据。
        List<String> external = new ArrayList<String>(Arrays.asList(positions.nodeId(), times.nodeId(),
                clock.nodeId(), increment.nodeId(), base.nodeId(), upper.nodeId()));
        Object config = null;
        if (arity == 3) {
            LogicalNode options = input(dag, delta, 2);
            if (!(options instanceof LiteralNode) || options.valueShape() != ValueShape.OBJECT) return Optional.empty();
            config = ((LiteralNode) options).value();
            external.add(options.nodeId());
        }
        TimeBucketKernel kernel;
        try {
            kernel = new TimeBucketKernel(config, literal(increment), literal(base), literal(upper));
        } catch (IllegalArgumentException invalid) {
            // 无效常量仍由原路径在求值时按 dft 恢复。
            return Optional.empty();
        }
        List<String> consumed = Arrays.asList(slice.nodeId(), delta.nodeId(), add.nodeId(), log.nodeId(), id);
        SequenceTransform.TimeBucket spec = new SequenceTransform.TimeBucket(kernel, (OperatorNode) slice,
                (OperatorNode) delta, (OperatorNode) add, (OperatorNode) log, (OperatorNode) cast);
        return Optional.of(spec.rewrite(this, (OperatorNode) cast, consumed, external));
    }

    private static boolean matches(OptimizedLogicalPlan plan, OperatorRegistry registry, LogicalNode node,
            SequenceMatchSemantic semantic, int arity) {
        return node.entityScopes().contains(EntityScope.ITEM)
                && SequenceMatchSupport.matchesSemantic(plan, registry, node, semantic, arity, ValueShape.SEQUENCE);
    }

    private static boolean part(OptimizedLogicalPlan plan, OperatorRegistry registry, LogicalNode node,
            SequenceMatchSemantic semantic, int arity) {
        return matches(plan, registry, node, semantic, arity) && SequenceMatchSupport.exclusive(plan, node);
    }

    private static LogicalNode input(LogicalDag dag, LogicalNode node, int index) {
        return dag.node(node.inputs().get(index).nodeId());
    }

    private static boolean number(LogicalNode node) {
        return node instanceof LiteralNode && ((LiteralNode) node).value() instanceof Number;
    }

    private static Number literal(LogicalNode node) {
        return (Number) ((LiteralNode) node).value();
    }
}
