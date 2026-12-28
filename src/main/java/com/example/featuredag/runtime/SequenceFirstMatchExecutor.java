package com.example.featuredag.runtime;

import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.builtin.SequenceFirstMatchLookup;
import com.example.featuredag.physical.PhysicalNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** C10：共享序列按组取值，候选键按行读取，失败由对应的特征输出边界处理。 */
public final class SequenceFirstMatchExecutor implements PhysicalExecutor {
    @Override
    public void validate(PhysicalNode node) {
        Map<String, Object> config = node.executorConfig();
        if (node.inputSlots().size() != 3 || node.logicalValueShape() != ValueShape.SCALAR
                || !(config.get("positionsOperator") instanceof String)
                || !(config.get("sliceOperator") instanceof String)
                || !(config.get("firstOperator") instanceof String)) {
            throw new IllegalArgumentException("Invalid sequence-first-match node: " + node.physicalNodeId());
        }
    }

    @Override
    public ValueHandle execute(PhysicalNode node, ExecutionContext context, RuntimeNodeState state) {
        ValueHandle values = context.requireSlot(node.inputSlots().get(0));
        ValueHandle labels = context.requireSlot(node.inputSlots().get(1));
        ValueHandle keys = context.requireSlot(node.inputSlots().get(2));
        Map<String, Object> config = node.executorConfig();
        List<Object> output = new ArrayList<Object>(Collections.<Object>nCopies(context.candidateCount(), null));
        MissingRows missing = context.missingRows(node.outputSlot());
        for (int group = 0; group < context.onlineGroupCount(); group++) {
            int start = context.candidateGroupStart(group);
            int end = context.candidateGroupEnd(group);
            if (start == end || (missing != null && missing.covers(start, end))) continue;
            Object tags = labels instanceof RequestBatchValue
                    ? ((RequestBatchValue) labels).valueAt(group) : labels.raw();
            Object data = values instanceof RequestBatchValue
                    ? ((RequestBatchValue) values).valueAt(group) : values.raw();
            SequenceFirstMatchLookup lookup = new SequenceFirstMatchLookup(
                    tags, data, (String) config.get("positionsOperator"),
                    (String) config.get("sliceOperator"), (String) config.get("firstOperator"));
            for (int row = start; row < end; row++) {
                if (missing != null && missing.contains(row)) continue;
                Object key = keys instanceof CandidateBatchValue
                        ? ((CandidateBatchValue) keys).valueAt(row)
                        : ((CandidateVectorValue) keys).valueAt(row);
                if (PhysicalExecutor.isFailure(data)) {
                    output.set(row, data);
                    continue;
                }
                if (PhysicalExecutor.isFailure(tags) || PhysicalExecutor.isFailure(key)) {
                    output.set(row, PhysicalExecutor.isFailure(tags) ? tags : key);
                    continue;
                }
                try {
                    output.set(row, lookup.lookup(key));
                } catch (RuntimeException error) {
                    output.set(row, PhysicalExecutor.candidateFailure(context, state, row, lookup.currentOperator(), error));
                }
            }
        }
        return context.isOnlineBatch() ? CandidateBatchValue.owned(output, node.logicalValueShape())
                : CandidateVectorValue.owned(output);
    }
}
