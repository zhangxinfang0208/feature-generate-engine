package com.example.featuredag.physical.rewrite;

import com.example.featuredag.api.SequenceTransformFusion;
import com.example.featuredag.operator.IntersectionMode;
import com.example.featuredag.operator.PositionIntersection;
import com.example.featuredag.operator.ProjectionMode;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class SequenceTransformModeTest {
    @Test public void standardRulesKeepTheirIdsAndPriorities() {
        var rules = new SequenceTransformFusion().rules();
        assertEquals(Map.of(
                "position-intersection-count", new PositionIntersectionRule(IntersectionMode.COUNT),
                "position-intersection", new PositionIntersectionRule(IntersectionMode.POSITIONS),
                "slice-delta", new SequenceProjectionRule(ProjectionMode.DELTA),
                "sequence-zip", new SequenceProjectionRule(ProjectionMode.ZIP)),
                rules.stream().collect(Collectors.toMap(PhysicalRewriteRule::ruleId, rule -> rule)));
        assertEquals(Map.of("position-intersection-count", 190, "position-intersection", 180,
                        "slice-delta", 170, "sequence-zip", 170),
                rules.stream().collect(Collectors.toMap(PhysicalRewriteRule::ruleId, PhysicalRewriteRule::priority)));
    }

    @Test public void nullModeCannotSilentlySelectAnotherOperation() {
        assertThrows(NullPointerException.class, () -> new PositionIntersectionRule(null));
        assertThrows(NullPointerException.class, () -> new SequenceProjectionRule(null));
        assertThrows(NullPointerException.class, () -> new SequenceTransform.Intersection("intersection", null));
        assertThrows(NullPointerException.class, () -> new SequenceTransform.Projection("zip_concat", null, List.of()));
        assertThrows(NullPointerException.class, () -> PositionIntersection.merge(List.of(), List.of(), null));
    }

    @SuppressWarnings("deprecation")
    @Test public void legacyBooleanEntryPointsKeepBothMappings() {
        for (boolean flag : List.of(true, false)) {
            var intersection = new PositionIntersectionRule(flag);
            var join = new SequenceTransform.Intersection("intersection", flag);
            assertSame(flag ? IntersectionMode.COUNT : IntersectionMode.POSITIONS, intersection.mode());
            assertSame(intersection.mode(), join.mode());
            assertEquals(flag, intersection.countOnly());
            assertEquals(flag, join.countOnly());
            assertEquals(flag ? 2 : List.of(0, 3),
                    PositionIntersection.merge(List.of(0, 2, 3), List.of(0, 1, 3), flag));

            var projection = new SequenceProjectionRule(flag);
            var transform = new SequenceTransform.Projection(flag ? "calc_delta_seq" : "zip_concat", flag, List.of());
            assertSame(flag ? ProjectionMode.DELTA : ProjectionMode.ZIP, projection.mode());
            assertSame(projection.mode(), transform.mode());
            assertEquals(flag, projection.delta());
            assertEquals(flag, transform.delta());
        }
    }
}
