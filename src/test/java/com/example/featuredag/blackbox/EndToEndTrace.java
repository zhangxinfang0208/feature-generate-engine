package com.example.featuredag.blackbox;

import com.example.featuredag.physical.PhysicalNode;
import com.example.featuredag.physical.PhysicalPlan;
import com.example.featuredag.runtime.CacheKind;
import com.example.featuredag.runtime.CacheStats;
import com.example.featuredag.runtime.ExecutionResult;
import com.example.featuredag.runtime.ExecutionStatus;
import com.example.featuredag.runtime.OperatorInvocationKind;
import com.example.featuredag.runtime.RuntimeNodeState;
import com.example.featuredag.runtime.RuntimeTraceObserver;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

/** 每个测试单独创建。记录实际执行的节点，不把仅装配或跳过的节点算作覆盖。 */
final class EndToEndTrace implements RuntimeTraceObserver {
    final Set<String> single = new LinkedHashSet<>();
    final Map<String, OperatorInvocationKind> batch = new LinkedHashMap<>();
    final Set<String> rules = new LinkedHashSet<>();
    final Set<CacheKind> cacheHits = EnumSet.noneOf(CacheKind.class);
    private ExecutionResult last;

    static <T> void assertCoverage(String path, Set<T> expected, Set<T> actual) {
        Set<T> missing = new LinkedHashSet<>(expected);
        missing.removeAll(actual);
        Set<T> unexpected = new LinkedHashSet<>(actual);
        unexpected.removeAll(expected);
        if (!missing.isEmpty() || !unexpected.isEmpty()) {
            fail(path + " missing=" + missing + ", unexpected=" + unexpected);
        }
    }

    @Override
    public void onExecutionFinished(String id, PhysicalPlan plan, ExecutionResult result) {
        last = result;
        for (Map.Entry<CacheKind, CacheStats> entry : result.cacheStats().entrySet()) {
            if (entry.getValue().hits() > 0) cacheHits.add(entry.getKey());
        }
        for (PhysicalNode node : plan.nodes()) {
            RuntimeNodeState state = result.nodeStates().get(node.physicalNodeId());
            if (state == null || state.status() != ExecutionStatus.SUCCESS) continue;
            OperatorInvocationKind kind = state.operatorInvocationKind();
            if (kind == null) continue;
            if (kind == OperatorInvocationKind.SPECIALIZED) {
                rules.add((String) node.executorConfig().get("rewriteRuleId"));
            } else if (kind == OperatorInvocationKind.SINGLE) {
                if (state.operatorFailureCount() == 0) single.add((String) node.executorConfig().get("operatorName"));
            } else if (state.batchRowCount() > state.operatorFailureCount()) {
                batch.put((String) node.executorConfig().get("operatorName"), kind);
            }
        }
    }

    void assertCache(CacheKind kind, long hits, long misses, long puts) {
        assertNotNull("No execution trace", last);
        assertEquals(kind.name(), new CacheStats(hits + misses, hits, misses, puts), last.cacheStats().get(kind));
    }

    void assertNoCache() {
        assertNotNull("No execution trace", last);
        assertTrue(last.cacheStats().toString(), last.cacheStats().isEmpty());
    }

    void assertWork(CacheKind kind, int inputs, int unique) {
        int visited = 0;
        int computed = 0;
        for (RuntimeNodeState state : last.nodeStates().values()) {
            if (state.cacheStats().containsKey(kind)) {
                visited += state.dedupInputCount();
                computed += state.uniqueInputCount();
            }
        }
        assertEquals(kind + " visits", inputs, visited);
        assertEquals(kind + " computations", unique, computed);
    }
}
