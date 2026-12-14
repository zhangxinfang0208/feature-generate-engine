package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.definition.FeatureRole;
import com.example.featuredag.definition.OutputPolicy;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceMatchMode;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.planning.LogicalDagOptimizer;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class SequenceFusionRulesTest {
    @Test
    public void rulesMatchIndependentlyAndPresenceWinsRegardlessOfRegistrationOrder() {
        var operators = OperatorRegistry.standard();
        var definitions = List.of(
                FeatureDefinition.builder().name("seq").role(FeatureRole.RAW)
                        .dataType(DataType.STRING).declaredValueShape(ValueShape.SEQUENCE)
                        .addEntityScope(EntityScope.USER).sourceBinding("seq").build(),
                FeatureDefinition.raw("app", DataType.STRING, EntityScope.ITEM, null),
                FeatureDefinition.derived("hit", DataType.INT,
                        "min(get_seq_length(find_indices(seq, app)), 1)", OutputPolicy.OUTPUT));
        var dag = new LogicalDagBuilder(new ExpressionParser(), operators).build(definitions, Set.of("hit"));
        var plan = new LogicalDagOptimizer(operators).analyze(dag);
        String min = dag.featureOutput("hit").producerNodeId();
        String length = dag.node(min).inputs().getFirst().nodeId();
        String positions = dag.node(length).inputs().getFirst().nodeId();

        var presence = new SequencePresenceRule();
        var frequency = new SequenceFrequencyRule();
        var hit = presence.match(plan, min, ExecutionEnvironment.ONLINE, operators).orElseThrow();
        var count = frequency.match(plan, length, ExecutionEnvironment.ONLINE, operators).orElseThrow();
        assertEquals(List.of(positions, length, min), hit.consumedNodeIds());
        assertEquals(List.of(positions, length), count.consumedNodeIds());
        assertEquals(count.externalInputNodeIds(), hit.externalInputNodeIds());
        assertEquals(count.executorId(), hit.executorId());
        assertSame(SequenceMatchMode.PRESENCE, hit.executorConfig().get("matchMode"));
        assertSame(SequenceMatchMode.FREQUENCY, count.executorConfig().get("matchMode"));
        assertTrue(presence.match(plan, min, ExecutionEnvironment.OFFLINE, operators).isEmpty());
        assertTrue(frequency.match(plan, length, ExecutionEnvironment.OFFLINE, operators).isEmpty());

        var registry = new PhysicalRewriteRegistry().register(frequency);
        assertEquals(Map.of(length, count), registry.select(plan, ExecutionEnvironment.ONLINE, operators));
        registry.register(presence);
        assertEquals(Map.of(min, hit), registry.select(plan, ExecutionEnvironment.ONLINE, operators));
        var reversed = new PhysicalRewriteRegistry().register(presence).register(frequency);
        assertEquals(Map.of(min, hit), reversed.select(plan, ExecutionEnvironment.ONLINE, operators));
    }
}
