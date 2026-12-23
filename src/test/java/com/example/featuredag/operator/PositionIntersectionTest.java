package com.example.featuredag.operator;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.*;

public class PositionIntersectionTest {
    @Test public void disjointInputsReturnZeroOrEmptyPositionsByMode() {
        List<Integer> left = Arrays.asList(0, 2);
        List<Integer> right = Arrays.asList(1, 3);

        assertEquals(0, PositionIntersection.merge(left, right, IntersectionMode.COUNT));
        Object positions = PositionIntersection.merge(left, right, IntersectionMode.POSITIONS);
        assertTrue(positions instanceof SequenceList.Positions);
        assertTrue(((SequenceList.Positions) positions).isEmpty());
    }

    @Test public void positionsGrowBeyondInitialCapacityWithoutDroppingOrPaddingMatches() {
        List<Integer> left = IntStream.range(0, 20).boxed().collect(Collectors.toList());
        for (int hits : new int[] {0, 1, 7, 8, 9, 16, 17, 19, 20}) {
            // 两边均有 20 个下标，改变交集大小以覆盖初始容量、连续扩容和末尾裁剪。
            List<Integer> right = IntStream.range(20 - hits, 40 - hits).boxed().collect(Collectors.toList());
            assertEquals(left.subList(20 - hits, 20), PositionIntersection.merge(left, right, IntersectionMode.POSITIONS));
            assertEquals(hits, PositionIntersection.merge(left, right, IntersectionMode.COUNT));
        }
    }

    @Test public void sortedPositionsMatchSingleForDenseSparseAndDisjointInputs() {
        OperatorRegistry operators = OperatorRegistry.standard();
        Random random = new Random(7);
        for (int cardinality : Arrays.asList(1, 2, 16, 512)) {
            for (int size : Arrays.asList(0, 1, 17, 513)) {
                List<Integer> a = IntStream.range(0, size).map(i -> random.nextInt(cardinality)).boxed().collect(Collectors.toList());
                List<Integer> b = IntStream.range(0, size / 2).map(i -> random.nextInt(cardinality)).boxed().collect(Collectors.toList());
                SequenceMatchIndex index = SequenceMatchIndex.positions(b.size(), b::get);
                for (int key : Arrays.asList(-1, 0, 1)) {
                    Object left = operators.evaluate("find_indices", Arrays.asList(a, key));
                    List<Integer> right = index.positionsOf(key);
                    List<?> expected = (List<?>) operators.evaluate("intersection", Arrays.asList(left, right));
                    assertEquals(expected, PositionIntersection.merge(left, right, IntersectionMode.POSITIONS));
                    assertEquals(expected.size(), PositionIntersection.merge(left, right, IntersectionMode.COUNT));
                    assertEquals(expected, PositionIntersection.merge(right, left, IntersectionMode.POSITIONS));
                }
            }
        }
    }
}
