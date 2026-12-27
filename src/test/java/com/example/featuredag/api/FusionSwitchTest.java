package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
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
    private static final String CONFIG = "{\"feature_set_name\":\"switch\",\"version\":\"1\",\"features\":[\n"
            + "  {\"name\":\"ids\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"apps\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"tags\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"times\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"key\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"name\":\"n\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"dft\":-1,\n"
            + "   \"expression\":\"get_seq_length(find_indices(ids,key))\"},\n"
            + "  {\"name\":\"hit\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"dft\":-1,\n"
            + "   \"expression\":\"min(get_seq_length(find_indices(apps,key)),1)\"},\n"
            + "  {\"name\":\"time\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"dft\":-1,\n"
            + "   \"expression\":\"first_element(slice_by_indices(times,find_indices(tags,key)))\"}\n"
            + "]}\n";

    private static InitOptions.Builder online() {
        return InitOptions.builder().environment(ExecutionEnvironment.ONLINE).propagateMissingInputs(true);
    }

    private static String plan(InitOptions options) {
        return FeatureDagEngine.init(CONFIG, options).describePhysicalPlan();
    }

    @Test
    public void oneSwitchEnablesStandardRulesAndPreservesColumnarResults() {
        assertFalse(online().build().fusionEnabled());
        FeatureDagEngine plain = FeatureDagEngine.init(CONFIG, online().fusionEnabled(false).build());
        FeatureDagEngine fused = FeatureDagEngine.init(CONFIG, online().fusionEnabled(true).build());
        assertFalse(plain.describePhysicalPlan().contains("SPECIALIZED/"));
        String plan = fused.describePhysicalPlan();
        assertTrue(plan.contains("matchMode=FREQUENCY"));
        assertTrue(plan.contains("matchMode=PRESENCE"));
        assertTrue(plan.contains("SPECIALIZED/sequence-first-match"));

        OnlineColumnarGenerateRequest request = new OnlineColumnarGenerateRequest(
                "r",
                Jdk8Compat.<String, List<?>>mapOf(
                        "ids", Jdk8Compat.listOf("a", "a"),
                        "apps", Jdk8Compat.listOf("a"),
                        "tags", Jdk8Compat.listOf("b", "a"),
                        "times", Jdk8Compat.listOf(10, 20)),
                Jdk8Compat.listOf("1", "2", "3"),
                Jdk8Compat.<String, List<?>>mapOf("key", Arrays.asList("a", "x", null)));
        Map<String, List<?>> columns = fused.generateColumnarResult(request).candidateFeatureColumns();
        assertEquals(
                Jdk8Compat.<String, List<?>>mapOf(
                        "n", Jdk8Compat.listOf(2, 0, -1),
                        "hit", Jdk8Compat.listOf(1, 0, -1),
                        "time", Jdk8Compat.listOf(20, -1, -1)),
                columns);
        assertEquals(plain.generateColumnarResult(request).candidateFeatureColumns(), columns);
    }

    @Test
    public void explicitListSelectsOnlyRequestedExtensionsAndSurvivesRebuilds() {
        InitOptions.Builder builder = online().fusionEnabled(true).addFusionExtension(new SequenceFirstMatchFusion());
        InitOptions selected = builder.build();
        assertThrows(UnsupportedOperationException.class, selected.resolvedFusionExtensions()::clear);
        InitOptions disabled = builder.fusionEnabled(false).build();
        assertEquals(selected.fusionExtensions(), disabled.fusionExtensions());
        assertTrue(disabled.resolvedFusionExtensions().isEmpty());
        assertFalse(plan(disabled).contains("SPECIALIZED/"));
        assertEquals(plan(selected), plan(builder.fusionEnabled(true).build()));
        assertTrue(builder.fusionExtensions(Jdk8Compat.<FusionExtension>listOf()).build()
                .resolvedFusionExtensions().isEmpty());
        assertTrue(builder.fusionExtensions(null).build().resolvedFusionExtensions().isEmpty());
        assertTrue(plan(selected).contains("SPECIALIZED/sequence-first-match"));
        assertFalse(plan(selected).contains("SPECIALIZED/sequence-match"));
    }

    @Test
    @SuppressWarnings("deprecation")
    public void disabledSwitchOverridesLegacyAndExplicitRegistrationsInEitherOrder() {
        FusionExtension extension = new FusionExtension() {
            public List<PhysicalRewriteRule> rules() { throw new AssertionError("rules"); }
            public String executorId() { throw new AssertionError("executorId"); }
            public PhysicalExecutor executor() { throw new AssertionError("executor"); }
            public boolean supportsBorrowedSequences() { throw new AssertionError("borrowed"); }
        };
        for (InitOptions options : Jdk8Compat.listOf(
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
        InitOptions.Builder offline = InitOptions.builder().environment(ExecutionEnvironment.OFFLINE).fusionEnabled(true);
        assertFalse(plan(offline.build()).contains("SPECIALIZED/"));
        AtomicInteger visits = new AtomicInteger();
        PhysicalRewriteRule probe = new PhysicalRewriteRule() {
            public String ruleId() { return "probe"; }
            public int priority() { return 1; }
            public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String root,
                    ExecutionEnvironment environment, OperatorRegistry operators) {
                assertEquals(ExecutionEnvironment.OFFLINE, environment);
                visits.incrementAndGet();
                return Optional.empty();
            }
        };
        FusionExtension plugin = new FusionExtension() {
            public List<PhysicalRewriteRule> rules() { return Jdk8Compat.listOf(probe); }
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
