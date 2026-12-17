package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.logical.OperatorNode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.OptimizedLogicalPlan;

import java.util.Arrays;
import java.util.Optional;

/** 两列共享字符串序列、默认分隔符、首次出现顺序。保留多消费者和用户自定义配置。 */
public final class GroupCountZipRule implements PhysicalRewriteRule {
    @Override public String ruleId() { return "group-count-zip"; }
    @Override public int priority() { return 185; }

    @Override
    public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String id,
            ExecutionEnvironment environment, OperatorRegistry operators) {
        if (environment != ExecutionEnvironment.ONLINE) return Optional.empty();
        LogicalNode root = plan.dag().node(id);
        if (root.entityScopes().contains(EntityScope.ITEM)
                || !SequenceMatchSupport.matchesSemantic(plan, operators, root,
                        SequenceMatchSemantic.GROUP_COUNT_CONCAT, 1, ValueShape.SEQUENCE)) return Optional.empty();
        LogicalNode zip = plan.dag().node(root.inputs().get(0).nodeId());
        if (!SequenceMatchSupport.exclusive(plan, zip)
                || !SequenceMatchSupport.matchesSemantic(plan, operators, zip,
                        SequenceMatchSemantic.ZIP, 2, ValueShape.SEQUENCE)) return Optional.empty();
        String left = zip.inputs().get(0).nodeId();
        String right = zip.inputs().get(1).nodeId();
        for (String source : Arrays.asList(left, right)) {
            LogicalNode column = plan.dag().node(source);
            if (column.outputType() != DataType.STRING || !SequenceMatchSupport.isSource(
                    plan.dag(), column, ValueShape.SEQUENCE)) return Optional.empty();
        }
        SequenceTransform.GroupZip spec = new SequenceTransform.GroupZip(
                ((OperatorNode) root).operatorName(), ((OperatorNode) zip).operatorName());
        return Optional.of(spec.rewrite(this, (OperatorNode) root,
                Arrays.asList(zip.nodeId(), id), Arrays.asList(left, right)));
    }
}
