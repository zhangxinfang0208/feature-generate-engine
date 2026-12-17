package com.example.featuredag.operator.builtin;

import com.example.featuredag.operator.ComputationGranularity;
import com.example.featuredag.operator.BorrowedArgumentsKernel;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorSemantic;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.operator.SequenceList;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * slice_by_indices：按下标切片。
 *
 * <p>不提供原生 BatchOperatorKernel：批内按 (group, sequence, indices) 键复用整个切片，
 * 但每行只省 O(下标数) 次取值，复用收益不足以覆盖批开销（实测 batch 劣化约 0.3x），
 * 由 SingleLoopBatchOperatorKernel 逐行适配，结果与 Single 完全一致。
 */
public final class SliceByIndicesOperator extends AbstractBuiltinOperator implements BorrowedArgumentsKernel {
    public SliceByIndicesOperator() {
        super("slice_by_indices", 2, 2, true, true,
                Collections.<OperatorSemantic>singletonList(SequenceMatchSemantic.SLICE));
    }

    @Override public ComputationGranularity granularity() {
        return ComputationGranularity.GATHER;
    }

    @Override
    public OperatorInference infer(List<OperatorInputMetadata> inputs) {
        // 输出元素类型、实体域和序列形状继承第一个输入，indices 只决定选择范围。
        return OperatorSupport.passThroughInference(inputs, 0);
    }

    @Override
    public Object evaluate(List<Object> arguments) {
        return slice(arguments.get(0), arguments.get(1));
    }

    private List<?> slice(Object rawSequence, Object rawIndices) {
        int sequenceSize = OperatorSupport.sequenceSize(rawSequence, name(), "sequence");
        int indexCount = OperatorSupport.sequenceSize(rawIndices, name(), "indices");
        if (rawSequence instanceof SequenceList<?>) {
            if (indexCount == 0) return Collections.emptyList();
            return ((SequenceList<?>) rawSequence).select(rawIndices, indexCount,
                    p -> checkedIndex(rawIndices, p, sequenceSize));
        }
        List<Object> result = new ArrayList<Object>(indexCount);
        // 每个下标先做整数和边界校验；允许重复下标，并严格保持 indices 的顺序。
        for (int position = 0; position < indexCount; position++) {
            int index = checkedIndex(rawIndices, position, sequenceSize);
            result.add(OperatorSupport.sequenceElementAt(
                    rawSequence, index, name(), "sequence"));
        }
        // result 为本次调用独占的局部列表，包装后不再修改，无需再次复制。
        return Collections.unmodifiableList(result);
    }

    private int checkedIndex(Object indices, int position, int size) {
        return OperatorSupport.asSequenceIndex(
                OperatorSupport.sequenceElementAt(indices, position, name(), "indices"),
                position, size, name());
    }
}
