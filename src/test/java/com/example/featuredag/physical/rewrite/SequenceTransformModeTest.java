package com.example.featuredag.physical.rewrite;

import com.example.featuredag.api.SequenceTransformFusion;
import com.example.featuredag.operator.IntersectionMode;
import com.example.featuredag.operator.PositionIntersection;
import com.example.featuredag.operator.ProjectionMode;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class SequenceTransformModeTest {
    @Test public void standardRulesKeepTheirIdsAndPriorities() {
        List<PhysicalRewriteRule> rules = new SequenceTransformFusion().rules();
        Map<String, PhysicalRewriteRule> byId = rules.stream()
                .collect(Collectors.toMap(PhysicalRewriteRule::ruleId, rule -> rule));
        assertEquals(4, byId.size());
        assertRule(byId, "position-intersection-count", PositionIntersectionCountRule.class, 190);
        assertRule(byId, "position-intersection", PositionIntersectionRule.class, 180);
        assertRule(byId, "slice-delta", SliceDeltaRule.class, 170);
        assertRule(byId, "sequence-zip", SequenceZipRule.class, 170);
        assertThrows(UnsupportedOperationException.class, () -> rules.set(0, new SequenceZipRule()));
    }

    private static void assertRule(Map<String, PhysicalRewriteRule> byId, String id,
            Class<? extends PhysicalRewriteRule> type, int priority) {
        PhysicalRewriteRule rule = byId.get(id);
        assertNotNull(id, rule);
        assertEquals(type, rule.getClass());
        assertEquals(priority, rule.priority());
    }

    @Test public void projectionFreezesItsColumnsAndKeepsValueSemantics() {
        List<SequenceTransform.Column> source = new ArrayList<>();
        source.add(new SequenceTransform.Column(0, "slice_by_indices"));
        source.add(new SequenceTransform.Column(2, null));
        SequenceTransform.Projection plan = new SequenceTransform.Projection("zip_concat", ProjectionMode.ZIP, source);
        source.clear();
        assertEquals(2, plan.columns().size());
        assertThrows(UnsupportedOperationException.class, () -> plan.columns().clear());
        SequenceTransform.Projection other = new SequenceTransform.Projection("zip_concat", ProjectionMode.ZIP,
                Arrays.asList(new SequenceTransform.Column(0, "slice_by_indices"), new SequenceTransform.Column(2, null)));
        assertEquals(plan, other);
        assertEquals(plan.hashCode(), other.hashCode());
        assertThrows(NullPointerException.class, () -> new SequenceTransform.Projection(
                "zip_concat", ProjectionMode.ZIP, Collections.singletonList(null)));
    }

    @SuppressWarnings("deprecation")
    @Test public void nullModeCannotSilentlySelectAnotherOperation() {
        assertThrows(NullPointerException.class, () -> new PositionIntersectionRule(null));
        assertThrows(NullPointerException.class, () -> new SequenceProjectionRule(null));
        assertThrows(NullPointerException.class, () -> new SequenceTransform.Intersection("intersection", null));
        assertThrows(NullPointerException.class, () -> new SequenceTransform.Projection("zip_concat", null, Collections.emptyList()));
        assertThrows(NullPointerException.class, () -> PositionIntersection.merge(Collections.emptyList(), Collections.emptyList(), null));
    }

    @SuppressWarnings("deprecation")
    @Test public void legacyBooleanEntryPointsKeepBothMappings() {
        for (boolean flag : Arrays.asList(true, false)) {
            PositionIntersectionRule intersection = new PositionIntersectionRule(flag);
            SequenceTransform.Intersection join = new SequenceTransform.Intersection("intersection", flag);
            assertSame(flag ? IntersectionMode.COUNT : IntersectionMode.POSITIONS, intersection.mode());
            assertSame(intersection.mode(), join.mode());
            assertEquals(flag, intersection.countOnly());
            assertEquals(flag, join.countOnly());
            assertEquals(flag ? 2 : Arrays.asList(0, 3),
                    PositionIntersection.merge(Arrays.asList(0, 2, 3), Arrays.asList(0, 1, 3), flag));

            SequenceProjectionRule projection = new SequenceProjectionRule(flag);
            SequenceTransform.Projection transform = new SequenceTransform.Projection(
                    flag ? "calc_delta_seq" : "zip_concat", flag, Collections.emptyList());
            assertSame(flag ? ProjectionMode.DELTA : ProjectionMode.ZIP, projection.mode());
            assertSame(projection.mode(), transform.mode());
            assertEquals(flag, projection.delta());
            assertEquals(flag, transform.delta());
        }
    }
}
