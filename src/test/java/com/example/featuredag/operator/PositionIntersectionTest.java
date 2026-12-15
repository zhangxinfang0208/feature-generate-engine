package com.example.featuredag.operator;

import org.junit.Test;

import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import static org.junit.Assert.*;

public class PositionIntersectionTest {
    @Test public void sortedPositionsMatchSingleForDenseSparseAndDisjointInputs() {
        OperatorRegistry operators = OperatorRegistry.standard();
        Random random = new Random(7);
        for (int cardinality : List.of(1, 2, 16, 512)) {
            for (int size : List.of(0, 1, 17, 513)) {
                var a = IntStream.range(0, size).map(i -> random.nextInt(cardinality)).boxed().toList();
                var b = IntStream.range(0, size / 2).map(i -> random.nextInt(cardinality)).boxed().toList();
                var index = SequenceMatchIndex.positions(b.size(), b::get);
                for (int key : List.of(-1, 0, 1)) {
                    Object left = operators.evaluate("find_indices", List.of(a, key));
                    List<Integer> right = index.positionsOf(key);
                    List<?> expected = (List<?>) operators.evaluate("intersection", List.of(left, right));
                    assertEquals(expected, PositionIntersection.merge(left, right, IntersectionMode.POSITIONS));
                    assertEquals(expected.size(), PositionIntersection.merge(left, right, IntersectionMode.COUNT));
                    assertEquals(expected, PositionIntersection.merge(right, left, IntersectionMode.POSITIONS));
                }
            }
        }
    }
}
