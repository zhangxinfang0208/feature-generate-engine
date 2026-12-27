package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.definition.FeatureRole;
import com.example.featuredag.definition.OutputPolicy;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceMatchMode;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.LogicalDagOptimizer;
import com.example.featuredag.planning.OptimizedLogicalPlan;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class SequenceFusionRulesTest {
    @Test
    public void rulesMatchIndependentlyAndPresenceWinsRegardlessOfRegistrationOrder() {
        OperatorRegistry operators = OperatorRegistry.standard();
        List<FeatureDefinition> definitions = Jdk8Compat.listOf(
                FeatureDefinition.builder().name("seq").role(FeatureRole.RAW)
                        .dataType(DataType.STRING).declaredValueShape(ValueShape.SEQUENCE)
                        .addEntityScope(EntityScope.USER).sourceBinding("seq").build(),
                FeatureDefinition.raw("app", DataType.STRING, EntityScope.ITEM, null),
                FeatureDefinition.derived("hit", DataType.INT,
                        "min(get_seq_length(find_indices(seq, app)), 1)", OutputPolicy.OUTPUT));
        LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), operators)
                .build(definitions, Jdk8Compat.setOf("hit"));
        OptimizedLogicalPlan plan = new LogicalDagOptimizer(operators).analyze(dag);
        String min = dag.featureOutput("hit").producerNodeId();
        String length = Jdk8Compat.first(dag.node(min).inputs()).nodeId();
        String positions = Jdk8Compat.first(dag.node(length).inputs()).nodeId();

        SequencePresenceRule presence = new SequencePresenceRule();
        SequenceFrequencyRule frequency = new SequenceFrequencyRule();
        PhysicalRewrite hit = presence.match(plan, min, ExecutionEnvironment.ONLINE, operators).get();
        PhysicalRewrite count = frequency.match(plan, length, ExecutionEnvironment.ONLINE, operators).get();
        assertEquals(Jdk8Compat.listOf(positions, length, min), hit.consumedNodeIds());
        assertEquals(Jdk8Compat.listOf(positions, length), count.consumedNodeIds());
        assertEquals(count.externalInputNodeIds(), hit.externalInputNodeIds());
        assertEquals(count.executorId(), hit.executorId());
        assertSame(SequenceMatchMode.PRESENCE, hit.executorConfig().get("matchMode"));
        assertSame(SequenceMatchMode.FREQUENCY, count.executorConfig().get("matchMode"));
        assertFalse(presence.match(plan, min, ExecutionEnvironment.OFFLINE, operators).isPresent());
        assertFalse(frequency.match(plan, length, ExecutionEnvironment.OFFLINE, operators).isPresent());

        PhysicalRewriteRegistry registry = new PhysicalRewriteRegistry().register(frequency);
        assertEquals(Jdk8Compat.mapOf(length, count), registry.select(plan, ExecutionEnvironment.ONLINE, operators));
        registry.register(presence);
        assertEquals(Jdk8Compat.mapOf(min, hit), registry.select(plan, ExecutionEnvironment.ONLINE, operators));
        PhysicalRewriteRegistry reversed = new PhysicalRewriteRegistry().register(presence).register(frequency);
        assertEquals(Jdk8Compat.mapOf(min, hit), reversed.select(plan, ExecutionEnvironment.ONLINE, operators));
    }
}
