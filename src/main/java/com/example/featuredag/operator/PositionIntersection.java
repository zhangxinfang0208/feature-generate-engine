package com.example.featuredag.operator;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** 仅供规划期已证明两侧都是严格递增 INT 下标的路径使用。 */
public final class PositionIntersection {
    private PositionIntersection() {}

    public static Object merge(Object left, Object right, boolean countOnly) {
        int leftSize = size(left);
        int rightSize = size(right);
        int limit = Math.min(leftSize, rightSize);
        int[] matches = null;
        int count = 0;
        int i = 0;
        int j = 0;
        while (i < leftSize && j < rightSize) {
            int a = position(left, i);
            int b = position(right, j);
            if (a == b) {
                if (!countOnly) {
                    if (matches == null) matches = new int[Math.min(8, limit)];
                    else if (count == matches.length) {
                        matches = Arrays.copyOf(matches, count + Math.min(count, limit - count));
                    }
                    matches[count] = a;
                }
                count++;
            }
            if (a <= b) i++;
            if (a >= b) j++;
        }
        if (countOnly) return count;
        if (matches == null) return Collections.emptyList();
        // 交集仍严格递增，可让同一选择上的多列切片复用下标数组。
        return new SequenceList.Positions(matches.length == count ? matches : Arrays.copyOf(matches, count));
    }

    private static int size(Object input) {
        return input instanceof OperatorSequence ? ((OperatorSequence) input).size() : ((List<?>) input).size();
    }

    private static int position(Object input, int index) {
        if (input instanceof SequenceList.Positions) return ((SequenceList.Positions) input).positionAt(index);
        return (Integer) (input instanceof OperatorSequence
                ? ((OperatorSequence) input).elementAt(index) : ((List<?>) input).get(index));
    }
}
