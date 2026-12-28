package com.example.featuredag.operator;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.runtime.SequenceBlock;
import com.example.featuredag.runtime.SequenceView;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * 首期算子对事件序列视图（OperatorSequence）的消费能力与直通求值（JUnit 4）。
 * 覆盖 supportsSequenceView 声明表、Single 直通求值、Native Batch 求值，
 * 以及 zip_concat / calc_delta_seq 对事件 Map 元素的元素级拒绝。
 */
public final class SequenceViewOperatorSupportTest {
    @Test
    public void sequenceViewCapabilitiesAndDirectEvaluation() {
        OperatorRegistry registry = OperatorRegistry.standard();
        Map<String, Boolean> expected = Jdk8Compat.<String, Boolean>mapOfEntries(
                Jdk8Compat.entry("discrete", true),
                Jdk8Compat.entry("log_base", true),
                Jdk8Compat.entry("slice_by_indices", true),
                Jdk8Compat.entry("find_indices", true),
                Jdk8Compat.entry("get_seq_length", true),
                Jdk8Compat.entry("count_distinct", true),
                Jdk8Compat.entry("zip_concat", true),
                Jdk8Compat.entry("list_concat", true),
                Jdk8Compat.entry("hit", true),
                Jdk8Compat.entry("calc_delta_seq", true),
                Jdk8Compat.entry("to_int", true),
                Jdk8Compat.entry("to_bigint", true));
        for (Map.Entry<String, Boolean> entry : expected.entrySet()) {
            assertEquals(
                    entry.getKey() + " supportsSequenceView",
                    entry.getValue(),
                    registry.require(entry.getKey()).supportsSequenceView());
        }

        Map<String, Object> first = Jdk8Compat.<String, Object>mapOf(
                "itemId", "item-1", "industryId", "keep", "timestamp", 1L,
                "eventType", "click", "value", 1.0, "score", 9.0);
        Map<String, Object> second = Jdk8Compat.<String, Object>mapOf(
                "itemId", "item-2", "industryId", "drop", "timestamp", 2L,
                "eventType", "view", "value", 2.0);
        Map<String, Object> third = Jdk8Compat.<String, Object>mapOf(
                "itemId", "item-3", "industryId", "keep", "timestamp", 3L,
                "eventType", "click", "value", 3.0);
        SequenceBlock block = new SequenceBlock(
                "sequence-view-capabilities", 1L, Jdk8Compat.listOf(first, second, third));
        SequenceView view = SequenceView.filterByColumn(block, "industryId", "keep");

        assertEquals(Integer.valueOf(2), registry.evaluate("get_seq_length", Jdk8Compat.<Object>listOf(view)));
        assertEquals(Integer.valueOf(2), registry.evaluate("count_distinct", Jdk8Compat.<Object>listOf(view)));
        assertEquals(Jdk8Compat.listOf(1), registry.evaluate("find_indices", Jdk8Compat.<Object>listOf(view, third)));
        assertEquals(Jdk8Compat.listOf(third),
                registry.evaluate("slice_by_indices", Jdk8Compat.<Object>listOf(view, Jdk8Compat.listOf(1))));

        Map<String, Object> hitFirst = Jdk8Compat.<String, Object>mapOf("key", "a", "selected", true, "value", 1);
        Map<String, Object> hitSecond = Jdk8Compat.<String, Object>mapOf("key", "b", "selected", false, "value", 2);
        Map<String, Object> hitThird = Jdk8Compat.<String, Object>mapOf("key", "a", "selected", true, "value", 3);
        SequenceView hitView = SequenceView.filterByColumn(
                new SequenceBlock(
                        "hit-sequence-view",
                        1L,
                        Jdk8Compat.listOf(hitFirst, hitSecond, hitThird)),
                "selected",
                true);
        assertEquals(
                Jdk8Compat.listOf(hitFirst, hitThird),
                registry.evaluate("hit", Jdk8Compat.<Object>listOf(hitView, Jdk8Compat.listOf("a"))));

        // 当前 SequenceView 承载事件 Map；list_concat 能直接消费视图并给出元素级拒绝。
        IllegalArgumentException listConcatFailure = assertThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate("list_concat", Jdk8Compat.<Object>listOf(view, Jdk8Compat.listOf("suffix"))));
        assertTrue(listConcatFailure.getMessage().contains("event"));

        // 事件元素无既定字符串契约：zip_concat 拒绝拼接，避免把事件结构 dump 固化为特征值。
        IllegalArgumentException zipFailure = assertThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate("zip_concat", Jdk8Compat.<Object>listOf(view, view)));
        assertTrue(zipFailure.getMessage().contains("event"));

        // calc_delta_seq 不做隐式数值投影：事件序列保持拒绝并给出明确错误。
        IllegalArgumentException deltaFailure = assertThrows(
                IllegalArgumentException.class,
                () -> registry.evaluate("calc_delta_seq", Jdk8Compat.<Object>listOf(Jdk8Compat.listOf(first, second), 1.0)));
        assertTrue(deltaFailure.getMessage().contains("numeric"));

        BatchOperatorCall call = new BatchOperatorCall(
                new FixedBatchLayout(BatchDomain.OFFLINE_ROW, 2),
                Jdk8Compat.<BatchColumn>listOf(
                        new ListBatchColumn(Jdk8Compat.listOf(view, view)),
                        new ListBatchColumn(Jdk8Compat.listOf(first, third))));
        assertEquals(
                Jdk8Compat.listOf(0),
                registry.evaluateBatch("find_indices", call, BatchKernelKind.NATIVE)
                        .values().valueAt(0));
        assertEquals(
                Jdk8Compat.listOf(1),
                registry.evaluateBatch("find_indices", call, BatchKernelKind.NATIVE)
                        .values().valueAt(1));
    }

    @Test
    public void zipPreservesTextOfMixedColumnsAndEmptyDelimiter() {
        OperatorRegistry registry = OperatorRegistry.standard();
        List<?> numbers = java.util.Arrays.<Object>asList(-0.0, Float.MIN_VALUE, Long.MIN_VALUE, null);
        List<String> suffix = Jdk8Compat.listOf("a", "b", "c", "d");
        assertEquals(Jdk8Compat.listOf("-0.0a1", "1.4E-45b2", "-9223372036854775808c3", "nulld4"),
                registry.evaluate("zip_concat", Jdk8Compat.<Object>listOf(numbers, suffix, Jdk8Compat.listOf(1, 2, 3, 4),
                        Jdk8Compat.mapOf("delimiter", ""))));
    }

    private static final class FixedBatchLayout implements BatchLayout {
        private final BatchDomain domain;
        private final int rowCount;

        private FixedBatchLayout(BatchDomain domain, int rowCount) {
            this.domain = domain;
            this.rowCount = rowCount;
        }

        @Override
        public BatchDomain domain() {
            return domain;
        }

        @Override
        public int rowCount() {
            return rowCount;
        }

        @Override
        public int groupIndexAt(int rowIndex) {
            return domain == BatchDomain.ONLINE_CANDIDATE ? rowIndex / 2 : -1;
        }

        @Override
        public int indexInGroupAt(int rowIndex) {
            return domain == BatchDomain.ONLINE_CANDIDATE ? rowIndex % 2 : rowIndex;
        }
    }
}
