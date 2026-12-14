package com.example.featuredag.runtime;

import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.SequenceMatchIndex;
import com.example.featuredag.operator.SequenceMatchMode;
import com.example.featuredag.physical.PhysicalNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** C10：按物理计划统计请求序列中每个候选键的出现次数或是否存在。 */
public final class SequenceMatchExecutor implements PhysicalExecutor {
    @Override
    public void validate(PhysicalNode node) {
        if (node.inputSlots().size() != 2
                || !(node.executorConfig().get("matchMode") instanceof SequenceMatchMode)
                || !(node.executorConfig().get("sourceOperator") instanceof String)) {
            throw new IllegalArgumentException("Invalid sequence-match node: " + node.physicalNodeId());
        }
    }

    @Override
    public ValueHandle execute(PhysicalNode node, ExecutionContext context, RuntimeNodeState state) {
        var seq = context.requireSlot(node.inputSlots().get(0));
        var keys = context.requireSlot(node.inputSlots().get(1));
        SequenceMatchMode mode = (SequenceMatchMode) node.executorConfig().get("matchMode");
        String operator = (String) node.executorConfig().get("sourceOperator");
        var output = new ArrayList<Object>(Collections.nCopies(context.candidateCount(), null));
        var missing = context.missingRows(node.outputSlot());
        for (int group = 0; group < context.onlineGroupCount(); group++) {
            int start = context.candidateGroupStart(group);
            int end = context.candidateGroupEnd(group);
            if (start == end || (missing != null && missing.covers(start, end))) continue;
            Object raw = seq instanceof RequestBatchValue batch ? batch.valueAt(group) : seq.raw();
            SequenceMatchIndex index = null;
            boolean scanned = false;
            for (int row = start; row < end; row++) {
                if (missing != null && missing.contains(row)) continue;
                Object key = keys instanceof CandidateBatchValue batch ? batch.valueAt(row)
                        : ((CandidateVectorValue) keys).valueAt(row);
                if (raw instanceof EvaluationFailure || key instanceof EvaluationFailure) {
                    output.set(row, raw instanceof EvaluationFailure ? raw : key);
                    continue;
                }
                try {
                    // C10：首个健康行保持原批内核的线性比较，失败不推进建表状态。
                    // 即使只判命中也扫描至末尾，保留后续非法元素的异常语义。
                    if (!scanned) {
                        int count = scan(raw, key, operator);
                        output.set(row, mode == SequenceMatchMode.PRESENCE ? Math.min(count, 1) : count);
                        scanned = true;
                        continue;
                    }
                    if (index == null) {
                        index = raw instanceof OperatorSequence view
                                ? SequenceMatchIndex.counts(view.size(), view::elementAt, mode)
                                : SequenceMatchIndex.counts((List<?>) raw, mode);
                    }
                    output.set(row, index.count(key));
                } catch (RuntimeException error) {
                    String at = context.isOnlineBatch()
                            ? "online batch group " + group + " (" + context.onlineGroupExecutionId(group)
                                    + "), candidate " + (row - start)
                            : "candidate " + row;
                    output.set(row, EvaluationFailure.operatorRow(node.physicalNodeId(), at, operator, error));
                    state.addOperatorFailures(1);
                }
            }
        }
        return context.isOnlineBatch() ? CandidateBatchValue.owned(output, node.logicalValueShape())
                : CandidateVectorValue.owned(output);
    }

    private static int scan(Object raw, Object key, String operator) {
        int count = 0;
        if (raw instanceof OperatorSequence view) {
            int size = view.size();
            for (int i = 0; i < size; i++) {
                if (Objects.equals(view.elementAt(i), key)) count++;
            }
        } else if (raw instanceof List<?> list) {
            for (int i = 0, size = list.size(); i < size; i++) {
                if (Objects.equals(list.get(i), key)) count++;
            }
        } else {
            throw new IllegalArgumentException(operator + " expects a sequence for sequence, got: "
                    + (raw == null ? "null" : raw.getClass().getName()));
        }
        return count;
    }
}
