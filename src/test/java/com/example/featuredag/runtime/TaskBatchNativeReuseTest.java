package com.example.featuredag.runtime;

import com.example.featuredag.definition.*;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.PhysicalPlanner;
import com.example.featuredag.planning.LogicalDagOptimizer;
import org.junit.Test;

import java.util.AbstractList;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.Set;

import static org.junit.Assert.assertEquals;

public class TaskBatchNativeReuseTest {
    @Test
    public void sharesASequenceIndexWithinAGroupAndSeparatesGroupsEvenForSameReference() {
        var registry = OperatorRegistry.standard();
        var history = FeatureDefinition.builder().name("history").role(FeatureRole.RAW)
                .dataType(DataType.STRING).declaredValueShape(ValueShape.SEQUENCE)
                .entityScopes(Set.of(EntityScope.USER)).sourceBinding("history").build();
        var key = FeatureDefinition.raw("key", DataType.STRING, EntityScope.TASK, null);
        var hits = FeatureDefinition.derived("hits", DataType.INT, "find_indices(history,key)", OutputPolicy.OUTPUT);
        var dag = new LogicalDagBuilder(new ExpressionParser(), registry)
                .build(List.of(history, key, hits), Set.of("hits"));
        var plan = new PhysicalPlanner(registry).plan(new LogicalDagOptimizer(registry).analyze(dag),
                ExecutionEnvironment.ONLINE, "reuse");
        var sequence = new CountingSequence();
        Map<String, Object> shared = Map.of("history", sequence);
        List<Map<String, Object>> keys = List.of(Map.of("key", "a"), Map.of("key", "b"), Map.of("key", "c"));
        List<List<Map<String, Object>>> noCandidates = List.of(List.of(), List.of(), List.of());
        var context = ExecutionContext.onlineTaskBatch("r", List.of("g1", "g2"), List.of(shared, shared),
                List.of(List.of("a", "b", "c"), List.of("a", "b", "c")),
                List.of(keys, keys), List.of(noCandidates, noCandidates));
        var result = new DagRuntime(registry).execute(plan, context);
        assertEquals(List.of(List.of(0, 2), List.of(1), List.of(), List.of(0, 2), List.of(1), List.of()),
                result.feature("hits").raw());
        // 每组第一次查询扫描一次，第二次建索引再扫描一次，第三次直接查表。
        assertEquals(2 * 2 * sequence.size(), sequence.reads);
    }

    private static final class CountingSequence extends AbstractList<String> implements RandomAccess {
        private final List<String> values = List.of("a", "b", "a");
        private int reads;
        @Override public String get(int index) { reads++; return values.get(index); }
        @Override public int size() { return values.size(); }
    }
}
