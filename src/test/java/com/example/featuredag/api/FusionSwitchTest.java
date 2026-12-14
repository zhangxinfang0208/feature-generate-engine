package com.example.featuredag.api;

import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.rewrite.PhysicalRewrite;
import com.example.featuredag.physical.rewrite.PhysicalRewriteRule;
import com.example.featuredag.planning.OptimizedLogicalPlan;
import com.example.featuredag.runtime.PhysicalExecutor;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class FusionSwitchTest {
    // 三条独立链避免共享 find_indices 节点触发 C9 的保护。
    private static final String CONFIG = """
            {"feature_set_name":"switch","version":"1","features":[
              {"name":"ids","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"apps","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"tags","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"times","definition_type":"BASE","type":"INT","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"key","definition_type":"BASE","type":"STRING","entity_scopes":["ITEM"]},
              {"name":"n","definition_type":"DERIVED","type":"INT","dft":-1,
               "expression":"get_seq_length(find_indices(ids,key))"},
              {"name":"hit","definition_type":"DERIVED","type":"INT","dft":-1,
               "expression":"min(get_seq_length(find_indices(apps,key)),1)"},
              {"name":"time","definition_type":"DERIVED","type":"INT","dft":-1,
               "expression":"first_element(slice_by_indices(times,find_indices(tags,key)))"}
            ]}
            """;

    private static InitOptions.Builder online() {
        return InitOptions.builder().environment(ExecutionEnvironment.ONLINE).propagateMissingInputs(true);
    }

    private static String plan(InitOptions options) {
        return FeatureDagEngine.init(CONFIG, options).describePhysicalPlan();
    }

    @Test
    public void oneSwitchEnablesStandardRulesAndPreservesColumnarResults() {
        assertFalse(online().build().fusionEnabled());
        var plain = FeatureDagEngine.init(CONFIG, online().fusionEnabled(false).build());
        var fused = FeatureDagEngine.init(CONFIG, online().fusionEnabled(true).build());
        assertFalse(plain.describePhysicalPlan().contains("SPECIALIZED/"));
        String plan = fused.describePhysicalPlan();
        assertTrue(plan.contains("matchMode=FREQUENCY"));
        assertTrue(plan.contains("matchMode=PRESENCE"));
        assertTrue(plan.contains("SPECIALIZED/sequence-first-match"));

        var request = new OnlineColumnarGenerateRequest("r", Map.of("ids", List.of("a", "a"),
                "apps", List.of("a"), "tags", List.of("b", "a"), "times", List.of(10, 20)),
                List.of("1", "2", "3"), Map.of("key", Arrays.asList("a", "x", null)));
        var columns = fused.generateColumnarResult(request).candidateFeatureColumns();
        assertEquals(Map.of("n", List.of(2, 0, -1), "hit", List.of(1, 0, -1),
                "time", List.of(20, -1, -1)), columns);
        assertEquals(plain.generateColumnarResult(request).candidateFeatureColumns(), columns);
    }

    @Test
    public void explicitListSelectsOnlyRequestedExtensionsAndSurvivesRebuilds() {
        var builder = online().fusionEnabled(true).addFusionExtension(new SequenceFirstMatchFusion());
        var selected = builder.build();
        assertThrows(UnsupportedOperationException.class, selected.resolvedFusionExtensions()::clear);
        var disabled = builder.fusionEnabled(false).build();
        assertEquals(selected.fusionExtensions(), disabled.fusionExtensions());
        assertTrue(disabled.resolvedFusionExtensions().isEmpty());
        assertFalse(plan(disabled).contains("SPECIALIZED/"));
        assertEquals(plan(selected), plan(builder.fusionEnabled(true).build()));
        assertTrue(builder.fusionExtensions(List.of()).build().resolvedFusionExtensions().isEmpty());
        assertTrue(builder.fusionExtensions(null).build().resolvedFusionExtensions().isEmpty());
        assertTrue(plan(selected).contains("SPECIALIZED/sequence-first-match"));
        assertFalse(plan(selected).contains("SPECIALIZED/sequence-match"));
    }

    @Test
    @SuppressWarnings("deprecation")
    public void disabledSwitchOverridesLegacyAndExplicitRegistrationsInEitherOrder() {
        var extension = new FusionExtension() {
            public List<PhysicalRewriteRule> rules() { throw new AssertionError("rules"); }
            public String executorId() { throw new AssertionError("executorId"); }
            public PhysicalExecutor executor() { throw new AssertionError("executor"); }
            public boolean supportsBorrowedSequences() { throw new AssertionError("borrowed"); }
        };
        for (var options : List.of(
                online().fusionEnabled(false).onlineSequenceFusion(true).addFusionExtension(extension).build(),
                online().onlineSequenceFusion(true).addFusionExtension(extension).fusionEnabled(false).build())) {
            assertFalse(options.fusionEnabled());
            assertEquals(plan(online().build()), plan(options));
        }
        String legacy = plan(online().onlineSequenceFusion(true).build());
        assertTrue(legacy.contains("SPECIALIZED/sequence-match"));
        assertFalse(legacy.contains("SPECIALIZED/sequence-first-match"));
    }

    @Test
    public void offlineRulesControlEligibilityAndDisabledPluginsAreSkipped() {
        var offline = InitOptions.builder().environment(ExecutionEnvironment.OFFLINE).fusionEnabled(true);
        assertFalse(plan(offline.build()).contains("SPECIALIZED/"));
        var visits = new AtomicInteger();
        var probe = new PhysicalRewriteRule() {
            public String ruleId() { return "probe"; }
            public int priority() { return 1; }
            public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String root,
                    ExecutionEnvironment environment, OperatorRegistry operators) {
                assertEquals(ExecutionEnvironment.OFFLINE, environment);
                visits.incrementAndGet();
                return Optional.empty();
            }
        };
        var plugin = new FusionExtension() {
            public List<PhysicalRewriteRule> rules() { return List.of(probe); }
            public String executorId() { return "offline-probe"; }
            public PhysicalExecutor executor() { return (node, context, state) -> { throw new AssertionError(); }; }
        };
        offline.fusionExtensions(FusionExtension.standard()).addFusionExtension(plugin);
        assertFalse(plan(offline.fusionEnabled(false).build()).contains("SPECIALIZED/"));
        assertEquals(0, visits.get());
        assertFalse(plan(offline.fusionEnabled(true).build()).contains("SPECIALIZED/"));
        assertTrue(visits.get() > 0);
    }
}
