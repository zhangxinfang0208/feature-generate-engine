package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.BatchOperatorResultBuilder;
import com.example.featuredag.operator.BorrowedArgumentsKernel;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.RecoverableBatchOperatorKernel;
import com.example.featuredag.operator.SequenceMatchIndex;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 按 key 集合过滤事件序列，保持源序列顺序并保留重复事件。 */
public final class HitOperator extends AbstractBuiltinOperator
        implements RecoverableBatchOperatorKernel, BorrowedArgumentsKernel {
    private static final String KEY_FIELD = "key";

    public HitOperator() {
        super("hit", 2, 2, true, true);
    }

    @Override
    public List<String> parameterNames() {
        return Arrays.asList("seq_kv", "seq_key");
    }

    @Override
    public OperatorInference infer(List<OperatorInputMetadata> inputs) {
        OperatorInputMetadata events = inputs.get(0);
        if (events.outputType() != DataType.EVENT_SEQUENCE
                || events.valueShape() != ValueShape.SEQUENCE) {
            throw new IllegalArgumentException(
                    "hit expects EVENT_SEQUENCE/SEQUENCE as its first argument");
        }
        OperatorInputMetadata keys = inputs.get(1);
        if (keys.outputType() != DataType.STRING
                || keys.valueShape() != ValueShape.SEQUENCE) {
            throw new IllegalArgumentException(
                    "hit expects STRING/SEQUENCE as its second argument");
        }
        return OperatorSupport.passThroughInference(inputs, 0);
    }

    @Override
    public Object evaluate(List<Object> arguments) {
        return scan(arguments.get(0), readKeys(arguments.get(1)));
    }

    @Override
    public BatchOperatorResult evaluateBatch(BatchOperatorCall call) {
        BatchOperatorResultBuilder result = new BatchOperatorResultBuilder(call.rowCount());
        SharedSequenceRun<SequenceMatchIndex> run = new SharedSequenceRun<SequenceMatchIndex>(call, 0);
        BitSet selected = new BitSet();
        for (int row = 0; row < call.rowCount(); row++) {
            Object events = call.arguments().get(0).valueAt(row);
            Object targets = call.arguments().get(1).valueAt(row);
            boolean shared = run.select(row, events);
            try {
                selected.clear();
                if (run.index == null) {
                    // 与 Single 相同，先检查所有查询键，再验证全部事件，包括空查询。
                    Set<String> keys = readKeys(targets);
                    int size = OperatorSupport.sequenceSize(events, name(), "event sequence");
                    if (!shared || size < SharedSequenceRun.MIN_SIZE) {
                        result.addValue(scan(events, size, keys));
                        continue;
                    }
                    run.index = SequenceMatchIndex.positions(size, i -> eventKey(eventAt(events, i), i));
                    for (String key : keys) run.index.markPositions(key, selected);
                } else {
                    int count = OperatorSupport.sequenceSize(targets, name(), "key sequence");
                    for (int i = 0; i < count; i++) run.index.markPositions(queryKey(targets, i), selected);
                }
                if (selected.isEmpty()) {
                    result.addValue(Collections.emptyList());
                    continue;
                }
                List<Object> matches = new ArrayList<Object>(selected.cardinality());
                for (int i = selected.nextSetBit(0); i >= 0; i = selected.nextSetBit(i + 1)) {
                    matches.add(eventAt(events, i));
                }
                result.addValue(OperatorSupport.freezeOwnedList(matches));
            } catch (RuntimeException error) {
                result.addFailure(error);
            }
        }
        return result.build();
    }

    private Set<String> readKeys(Object targets) {
        int count = OperatorSupport.sequenceSize(targets, name(), "key sequence");
        Set<String> keys = new HashSet<String>();
        for (int i = 0; i < count; i++) keys.add(queryKey(targets, i));
        return keys;
    }

    private String queryKey(Object targets, int index) {
        Object key = OperatorSupport.sequenceElementAt(targets, index, name(), "key sequence");
        if (!(key instanceof String)) {
            throw new IllegalArgumentException("hit query key at index " + index + " must be STRING, got: "
                    + OperatorSupport.typeName(key));
        }
        return (String) key;
    }

    private Object eventAt(Object events, int index) {
        return OperatorSupport.sequenceElementAt(events, index, name(), "event sequence");
    }

    private static String eventKey(Object rawEvent, int index) {
        if (!(rawEvent instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("hit event at index " + index + " must be Map, got: "
                    + OperatorSupport.typeName(rawEvent));
        }
        Map<?, ?> event = (Map<?, ?>) rawEvent;
        Object key = event.get(KEY_FIELD);
        if (key == null && !event.containsKey(KEY_FIELD)) {
            throw new IllegalArgumentException("hit event at index " + index + " is missing key field '"
                    + KEY_FIELD + "'");
        }
        if (!(key instanceof String)) {
            throw new IllegalArgumentException("hit event key at index " + index + " must be STRING, got: "
                    + OperatorSupport.typeName(key));
        }
        return (String) key;
    }

    private List<Object> scan(Object events, Set<String> keys) {
        return scan(events, OperatorSupport.sequenceSize(events, name(), "event sequence"), keys);
    }

    private List<Object> scan(Object events, int size, Set<String> keys) {
        List<Object> result = new ArrayList<Object>();
        for (int i = 0; i < size; i++) {
            Object event = eventAt(events, i);
            if (keys.contains(eventKey(event, i))) result.add(event);
        }
        return OperatorSupport.freezeOwnedList(result);
    }
}
