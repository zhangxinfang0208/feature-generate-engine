package com.example.featuredag.operator.builtin;

import com.example.featuredag.operator.SequenceMatchIndex;

import java.util.List;
import java.util.Objects;

/** 一个请求组独占的查询状态。下标按逻辑顺序升序生成，不物化切片。 */
public final class SequenceFirstMatchLookup {
    private final Object labels;
    private final Object values;
    private final String positionsOperator;
    private final String sliceOperator;
    private final String firstOperator;
    private boolean scanned;
    private SequenceMatchIndex index;
    private String currentOperator;

    public SequenceFirstMatchLookup(Object labels, Object values, String positionsOperator,
            String sliceOperator, String firstOperator) {
        this.labels = labels;
        this.values = values;
        this.positionsOperator = positionsOperator;
        this.sliceOperator = sliceOperator;
        this.firstOperator = firstOperator;
    }

    public String currentOperator() { return currentOperator; }

    public Object lookup(Object key) {
        currentOperator = positionsOperator;
        int size = OperatorSupport.sequenceSize(labels, positionsOperator, "sequence");
        int first;
        if (!scanned) {
            currentOperator = sliceOperator;
            int length = OperatorSupport.sequenceSize(values, sliceOperator, "sequence");
            first = scan(key, size, length);
        } else {
            if (index == null) index = SequenceMatchIndex.positions(size, this::labelAt);
            List<Integer> matches = index.positionsOf(key);
            currentOperator = sliceOperator;
            int length = OperatorSupport.sequenceSize(values, sliceOperator, "sequence");
            // 升序下标只需检查末项。越界时定位首个非法下标，以保留原切片的错误信息。
            if (!matches.isEmpty() && matches.get(matches.size() - 1) >= length) {
                for (int i = 0; i < matches.size(); i++) {
                    OperatorSupport.asSequenceIndex(matches.get(i), i, length, sliceOperator);
                }
            }
            first = matches.isEmpty() ? -1 : matches.get(0);
        }
        currentOperator = firstOperator;
        return FirstElementOperator.firstAt(values, first, firstOperator);
    }

    private int scan(Object key, int size, int length) {
        currentOperator = positionsOperator;
        int first = -1;
        int invalid = -1;
        int validCount = 0;
        // 全部遍历后再报告切片越界，首行无需哈希或创建下标列表。
        for (int i = 0; i < size; i++) {
            if (!Objects.equals(labelAt(i), key)) continue;
            if (first < 0) first = i;
            if (i < length) validCount++;
            else if (invalid < 0) invalid = i;
        }
        scanned = true;
        if (invalid >= 0) {
            currentOperator = sliceOperator;
            OperatorSupport.asSequenceIndex(invalid, validCount, length, sliceOperator);
        }
        return first;
    }

    private Object labelAt(int i) {
        return OperatorSupport.sequenceElementAt(labels, i, positionsOperator, "sequence");
    }
}
