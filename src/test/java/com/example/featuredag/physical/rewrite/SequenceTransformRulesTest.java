package com.example.featuredag.physical.rewrite;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.definition.FeatureRole;
import com.example.featuredag.definition.OutputPolicy;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.operator.IntersectionMode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.ProjectionMode;
import com.example.featuredag.planning.LogicalDagOptimizer;
import com.example.featuredag.planning.OptimizedLogicalPlan;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.example.featuredag.physical.ExecutionEnvironment.OFFLINE;
import static com.example.featuredag.physical.ExecutionEnvironment.ONLINE;
import static org.junit.Assert.*;

public class SequenceTransformRulesTest {
    private static final String JOIN = "intersection(find_indices(a,x),find_indices(b,y))";
    private static final String COUNT = "get_seq_length(" + JOIN + ")";
    private static final String SLICE = "slice_by_indices(ts," + JOIN + ")";
    private static final String DELTA = "calc_delta_seq(" + SLICE + ",1000)";
    private static final String ZIP = "zip_concat(" + SLICE + ",slice_by_indices(b," + JOIN + "))";
    private final OperatorRegistry operators = OperatorRegistry.standard();

    private OptimizedLogicalPlan plan(FeatureDefinition... outputs) {
        List<FeatureDefinition> definitions = new ArrayList<>();
        for (String name : Arrays.asList("a", "b", "ts")) {
            definitions.add(FeatureDefinition.builder().name(name).role(FeatureRole.RAW)
                    .dataType(DataType.INT).declaredValueShape(ValueShape.SEQUENCE)
                    .addEntityScope(EntityScope.USER).sourceBinding(name).build());
        }
        definitions.add(FeatureDefinition.raw("x", DataType.INT, EntityScope.ITEM, null));
        definitions.add(FeatureDefinition.raw("y", DataType.INT, EntityScope.ITEM, null));
        definitions.addAll(Arrays.asList(outputs));
        Set<String> targets = Stream.of(outputs).map(FeatureDefinition::name).collect(Collectors.toSet());
        LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), operators).build(definitions, targets);
        return new LogicalDagOptimizer(operators).analyze(dag);
    }

    private static FeatureDefinition output(String name, DataType type, String expression) {
        return FeatureDefinition.derived(name, type, expression, OutputPolicy.OUTPUT);
    }

    private Map<String, PhysicalRewrite> select(OptimizedLogicalPlan plan, PhysicalRewriteRule... rules) {
        PhysicalRewriteRegistry registry = new PhysicalRewriteRegistry();
        for (PhysicalRewriteRule rule : rules) registry.register(rule, SequenceTransform.EXECUTOR_ID);
        assertTrue(registry.select(plan, OFFLINE, operators).isEmpty());
        return registry.select(plan, ONLINE, operators);
    }

    @Test public void exclusiveCountWinsInEitherOrderAndKeepsBothPositionInputs() {
        OptimizedLogicalPlan plan = plan(output("n", DataType.INT, COUNT));
        String length = plan.dag().featureOutput("n").producerNodeId();
        String join = plan.dag().node(length).inputs().get(0).nodeId();
        PositionIntersectionCountRule count = new PositionIntersectionCountRule();
        PositionIntersectionRule positions = new PositionIntersectionRule();
        Map<String, PhysicalRewrite> counts = select(plan, count);
        Map<String, PhysicalRewrite> indices = select(plan, positions);
        assertEquals(Arrays.asList(join, length), counts.get(length).consumedNodeIds());
        assertEquals(Arrays.asList(join), indices.get(join).consumedNodeIds());
        assertEquals(2, counts.get(length).externalInputNodeIds().size());
        assertEquals(indices.get(join).externalInputNodeIds(), counts.get(length).externalInputNodeIds());
        assertEquals(counts, select(plan, positions, count));
        assertEquals(counts, select(plan, count, positions));
    }

    @Test public void sharedIntersectionIsNeverConsumedByCount() {
        OptimizedLogicalPlan plan = plan(output("n", DataType.INT, COUNT), output("values", DataType.INT, SLICE));
        PositionIntersectionCountRule count = new PositionIntersectionCountRule();
        PositionIntersectionRule positions = new PositionIntersectionRule();
        assertTrue(select(plan, count).isEmpty());
        Map<String, PhysicalRewrite> selected = select(plan, positions, count);
        assertEquals(1, selected.size());
        assertEquals(select(plan, positions), selected);
        PhysicalRewrite rewrite = selected.values().iterator().next();
        SequenceTransform.Intersection transform = (SequenceTransform.Intersection) rewrite.executorConfig().get("transform");
        assertSame(IntersectionMode.POSITIONS, transform.mode());
    }

    @Test public void sliceDeltaAndZipCanBeRegisteredIndependently() {
        SliceDeltaRule delta = new SliceDeltaRule();
        SequenceZipRule zip = new SequenceZipRule();
        OptimizedLogicalPlan times = plan(output("times", DataType.DOUBLE, DELTA));
        OptimizedLogicalPlan joined = plan(output("joined", DataType.STRING, ZIP));
        assertTrue(select(times, zip).isEmpty());
        assertTrue(select(joined, delta).isEmpty());
        PhysicalRewrite t = select(times, delta).get(times.dag().featureOutput("times").producerNodeId());
        PhysicalRewrite z = select(joined, zip).get(joined.dag().featureOutput("joined").producerNodeId());
        assertEquals(2, t.consumedNodeIds().size());
        assertEquals(3, z.consumedNodeIds().size());
        assertSame(ProjectionMode.DELTA, ((SequenceTransform.Projection) t.executorConfig().get("transform")).mode());
        assertSame(ProjectionMode.ZIP, ((SequenceTransform.Projection) z.executorConfig().get("transform")).mode());
    }

    @SuppressWarnings("deprecation")
    @Test public void legacyRegistrationsProduceTheSameRewrites() {
        PhysicalRewriteRule[] rules = {new PositionIntersectionCountRule(), new PositionIntersectionRule(),
                new SliceDeltaRule(), new SequenceZipRule()};
        for (OptimizedLogicalPlan plan : Arrays.asList(plan(output("n", DataType.INT, COUNT)),
                plan(output("time", DataType.DOUBLE, DELTA)), plan(output("joined", DataType.STRING, ZIP)))) {
            Map<String, PhysicalRewrite> expected = select(plan, rules);
            assertFalse(expected.isEmpty());
            assertEquals(expected, select(plan, new PositionIntersectionRule(true), new PositionIntersectionRule(false),
                    new SequenceProjectionRule(true), new SequenceProjectionRule(false)));
            assertEquals(expected, select(plan, new PositionIntersectionRule(IntersectionMode.COUNT),
                    new PositionIntersectionRule(IntersectionMode.POSITIONS),
                    new SequenceProjectionRule(ProjectionMode.DELTA), new SequenceProjectionRule(ProjectionMode.ZIP)));
        }
    }
}
