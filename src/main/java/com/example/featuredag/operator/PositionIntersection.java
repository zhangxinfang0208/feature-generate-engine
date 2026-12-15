package com.example.featuredag.operator;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** 仅供规划期已证明两侧都是严格递增 INT 下标的路径使用。 */
public final class PositionIntersection {
    // 首次命中时最多预留 8 个位置，后续按需扩容，容量不超过较短输入的长度。
    private static final int INITIAL_MATCH_CAPACITY = 8;

    private PositionIntersection() {}

    /** @deprecated 请直接指定 {@link IntersectionMode}。 */
    @Deprecated
    public static Object merge(Object left, Object right, boolean countOnly) {
        return merge(left, right, countOnly ? IntersectionMode.COUNT : IntersectionMode.POSITIONS);
    }

    public static Object merge(Object left, Object right, IntersectionMode mode) {
        Objects.requireNonNull(mode, "mode");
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
                if (mode == IntersectionMode.POSITIONS) {
                    if (matches == null) {
                        matches = new int[Math.min(INITIAL_MATCH_CAPACITY, limit)];
                    } else if (count == matches.length) {
                        matches = Arrays.copyOf(matches, count + Math.min(count, limit - count));
                    }
                    matches[count] = a;
                }
                count++;
            }
            if (a <= b) i++;
            if (a >= b) j++;
        }
        if (mode == IntersectionMode.COUNT) return count;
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
