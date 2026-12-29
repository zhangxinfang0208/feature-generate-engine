package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.BatchOperatorResultBuilder;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorSemantic;
import com.example.featuredag.operator.RecoverableBatchOperatorKernel;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.operator.SequenceMatchIndex;
import com.example.featuredag.operator.SequenceMatchSemantic;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 返回目标值在序列中的全部逻辑下标，未命中时返回不可变空列表。 */
public final class FindIndicesOperator extends AbstractBuiltinOperator
        implements RecoverableBatchOperatorKernel {
    private static final SequenceMatchIndex UNINDEXED = SequenceMatchIndex.positions(0, i -> null);

    public FindIndicesOperator() {
        super("find_indices", 2, 2, true, true,
                Collections.<OperatorSemantic>singletonList(SequenceMatchSemantic.POSITIONS));
    }

    @Override
    public OperatorInference infer(List<OperatorInputMetadata> inputs) {
        return OperatorSupport.fixedInference(inputs, DataType.INT, ValueShape.SEQUENCE);
    }

    @Override
    public Object evaluate(List<Object> arguments) {
        return find(arguments.get(0), arguments.get(1));
    }

    @Override
    public BatchOperatorResult evaluateBatch(BatchOperatorCall call) {
        BatchOperatorResultBuilder result = new BatchOperatorResultBuilder(call.rowCount());
        // C10：算法选择留在 Kernel 内；同组相邻行共享字符串序列时首行直接建索引，非连续复用在第二次查询时建索引。
        // 独立序列不支付全量索引成本；所有请求状态仅保存在本次调用的局部 Map 中。
        Map<OperatorSupport.IdentityBatchKey, SequenceMatchIndex> indexes =
                new LinkedHashMap<OperatorSupport.IdentityBatchKey, SequenceMatchIndex>();
        // 最近建好的索引按组号加序列引用缓存，连续重复行不再分配 IdentityBatchKey。
        int cachedGroupIndex = -1;
        Object cachedSequence = null;
        SequenceMatchIndex cachedIndex = null;
        for (int rowIndex = 0; rowIndex < call.rowCount(); rowIndex++) {
            Object sequence = call.arguments().get(0).valueAt(rowIndex);
            Object target = call.arguments().get(1).valueAt(rowIndex);
            int groupIndex = call.layout().groupIndexAt(rowIndex);
            try {
                SequenceMatchIndex index;
                if (cachedIndex != null && cachedGroupIndex == groupIndex
                        && cachedSequence == sequence) {
                    index = cachedIndex;
                } else {
                    OperatorSupport.IdentityBatchKey key = OperatorSupport.identityBatchKey(
                            groupIndex, sequence);
                    index = indexes.get(key);
                    if (index == null) {
                        if ((target == null || target instanceof String)
                                && sharedWithNext(call, rowIndex, groupIndex, sequence)) {
                            int size = OperatorSupport.sequenceSize(sequence, name(), "sequence");
                            index = SequenceMatchIndex.tryStringPositions(size, i ->
                                    OperatorSupport.sequenceElementAt(sequence, i, name(), "sequence"));
                        }
                        if (index == null) {
                            List<Integer> positions = find(sequence, target);
                            indexes.put(key, UNINDEXED);
                            result.addValue(positions);
                            continue;
                        }
                        indexes.put(key, index);
                    } else if (index == UNINDEXED) {
                        int size = OperatorSupport.sequenceSize(sequence, name(), "sequence");
                        index = SequenceMatchIndex.positions(size, i ->
                                OperatorSupport.normalizeMatchKey(
                                        OperatorSupport.sequenceElementAt(sequence, i, name(), "sequence")));
                        indexes.put(key, index);
                    }
                    cachedGroupIndex = groupIndex;
                    cachedSequence = sequence;
                    cachedIndex = index;
                }
                result.addValue(index.positionsOf(OperatorSupport.normalizeMatchKey(target)));
            } catch (RuntimeException error) {
                result.addFailure(error);
            }
        }
        return result.build();
    }

    private static boolean sharedWithNext(BatchOperatorCall call, int row, int group, Object sequence) {
        int next = row + 1;
        return next < call.rowCount() && call.layout().groupIndexAt(next) == group
                && call.arguments().get(0).valueAt(next) == sequence;
    }

    private List<Integer> find(Object rawSequence, Object target) {
        int sequenceSize = OperatorSupport.sequenceSize(rawSequence, name(), "sequence");
        // 首行扫描与批内索引均返回有序下标，保留字符串快路径、null 及整型载体间精确等值。
        if (OperatorSupport.isLongValueIntegral(target)) {
            final long expected = ((Number) target).longValue();
            return SequenceList.Positions.matching(sequenceSize, index ->
                    OperatorSupport.matchesIntegralLong(
                            OperatorSupport.sequenceElementAt(rawSequence, index, name(), "sequence"),
                            expected));
        }
        return SequenceList.Positions.matching(sequenceSize, index -> Objects.equals(
                OperatorSupport.sequenceElementAt(rawSequence, index, name(), "sequence"), target));
    }
}
