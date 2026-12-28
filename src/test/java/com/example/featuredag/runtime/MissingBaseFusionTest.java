package com.example.featuredag.runtime;

import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.SequenceKeyDomain;
import com.example.featuredag.operator.SequenceKeyDomains;
import org.junit.Test;

import java.util.Arrays;
import java.util.BitSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;

public class MissingBaseFusionTest {
    @Test public void groupedFusionOnlyBuildsAndQueriesForHealthyCandidates() {
        AtomicInteger builds = new AtomicInteger();
        AtomicInteger keys = new AtomicInteger();
        SequenceIndexProvider provider = new SequenceIndexProvider() {
            public SequenceKeyDomain keyDomain() { return SequenceKeyDomains.INDUSTRY; }
            public SequenceKeyExtractor keyExtractor() { return (block, row) -> block.columnValueAt("industryId", row); }
            public IndexValue build(SequenceValue value) {
                builds.incrementAndGet();
                // 索引内容已归一化，单独计数外部候选的查询次数。
                return SequenceKeyIndex.build(value, keyExtractor(), key -> key);
            }
            public Object normalizeQueryKey(Object key) {
                keys.incrementAndGet();
                return key;
            }
        };
        ExecutionContext context = ExecutionContext.onlineBatch(
                "batch",
                Jdk8Compat.listOf("missing-seq", "valid-seq"),
                Jdk8Compat.listOf(
                        Jdk8Compat.<String, Object>mapOf(),
                        Jdk8Compat.<String, Object>mapOf()),
                Jdk8Compat.listOf(
                        Jdk8Compat.listOf(Jdk8Compat.<String, Object>mapOf()),
                        Jdk8Compat.listOf(
                                Jdk8Compat.<String, Object>mapOf(),
                                Jdk8Compat.<String, Object>mapOf())));
        context.resultSlots().put("slot:sequence", new RequestBatchValue(
                Arrays.asList(null, SequenceKeyCountFailureRecoveryTest.sequence("valid")), ValueShape.SEQUENCE));
        context.resultSlots().put("slot:key", new CandidateBatchValue(Arrays.asList("a", null, "c"), ValueShape.SCALAR));
        BitSet groups = new BitSet();
        groups.set(0);
        context.setMissingRows("slot:sequence", MissingRows.owned(groups, 2));
        BitSet candidates = new BitSet();
        candidates.set(1);
        context.setMissingRows("slot:key", MissingRows.owned(candidates, 3));
        PhysicalExecutorRegistry executors = PhysicalExecutorRegistry.standard(new SequenceIndexRegistry().register(provider));
        ExecutionResult result = new DagRuntime(new OperatorRegistry(), executors, true)
                .execute(SequenceKeyCountFailureRecoveryTest.plan(), context);
        assertEquals(Jdk8Compat.listOf(-1, -1, 1), result.feature("result").raw());
        assertEquals(1, keys.get());
        assertEquals(1, builds.get());
        assertEquals(0, result.nodeStates().get("physical:specialized").operatorFailureCount());
    }
}
