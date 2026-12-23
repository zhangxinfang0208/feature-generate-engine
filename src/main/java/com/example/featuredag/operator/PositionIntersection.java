package com.example.featuredag.operator;

import java.util.List;
import java.util.Objects;

/** 仅供规划期或输入容器已证明两侧都是严格递增 INT 下标的路径使用。 */
public final class PositionIntersection {
    private PositionIntersection() {}

    public static Object merge(Object left, Object right, IntersectionMode mode) {
        Objects.requireNonNull(mode, "mode");
        int leftSize = size(left);
        int rightSize = size(right);
        SequenceList.Positions.Builder matches = mode == IntersectionMode.POSITIONS
                ? new SequenceList.Positions.Builder(Math.min(leftSize, rightSize)) : null;
        int count = 0;
        int i = 0;
        int j = 0;
        while (i < leftSize && j < rightSize) {
            int a = position(left, i);
            int b = position(right, j);
            if (a == b) {
                if (matches != null) matches.add(a);
                count++;
            }
            if (a <= b) i++;
            if (a >= b) j++;
        }
        if (matches == null) {
            return count;
        }
        return matches.build();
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
