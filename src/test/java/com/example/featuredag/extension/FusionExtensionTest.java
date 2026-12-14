package com.example.featuredag.extension;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.FeatureDagInitializationException;
import com.example.featuredag.api.FusionExtension;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.api.SequenceMatchFusion;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.PhysicalExecutorIds;
import com.example.featuredag.physical.rewrite.PhysicalRewrite;
import com.example.featuredag.physical.rewrite.PhysicalRewriteRule;
import com.example.featuredag.physical.rewrite.SequenceFrequencyRule;
import com.example.featuredag.planning.OptimizedLogicalPlan;
import com.example.featuredag.runtime.PhysicalExecutor;
import com.example.featuredag.runtime.SequenceMatchExecutor;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** 仅依赖公开接口，模拟业务工程复用已有子图匹配能力并注册自己的执行器。 */
public class FusionExtensionTest {
    private static final String CONFIG = """
            {"feature_set_name":"custom","version":"1","features":[
              {"name":"seq","definition_type":"BASE","type":"STRING","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"key","definition_type":"BASE","type":"STRING","entity_scopes":["ITEM"]},
              {"name":"n","definition_type":"DERIVED","type":"INT","expression":"get_seq_length(find_indices(seq,key))","dft":-9}
            ]}
            """;

    private record Extension(String executorId, List<PhysicalRewriteRule> rules,
            PhysicalExecutor executor) implements FusionExtension {}

    private record CountRule(String ruleId, int priority, String target) implements PhysicalRewriteRule {
        @Override
        public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String root, ExecutionEnvironment env,
                OperatorRegistry operators) {
            return new SequenceFrequencyRule().match(plan, root, env, operators)
                    .map(r -> new PhysicalRewrite(ruleId, priority, r.estimatedBenefit(), root,
                            r.consumedNodeIds(), r.externalInputNodeIds(), target, r.executionStage(),
                            r.executionMode(), r.cachePolicy(), r.materializationPolicy(),
                            r.failureRecoverySupported(), r.executorConfig()));
        }
    }

    private static InitOptions.Builder online() {
        return InitOptions.builder().environment(ExecutionEnvironment.ONLINE).propagateMissingInputs(true);
    }

    @Test
    public void externalExecutorWinsByPriorityAndSeesSnapshotsAcrossRequests() {
        var calls = new AtomicInteger();
        var retained = new AtomicReference<Object>();
        var count = new SequenceMatchExecutor();
        var plugin = new Extension("external-count", List.of(new CountRule("custom", 250, "external-count")),
                (node, context, state) -> {
                    calls.incrementAndGet();
                    retained.set(context.requireSlot(node.inputSlots().getFirst()).raw());
                    assertTrue(context.isMissing(node.outputSlot(), 1));
                    return count.execute(node, context, state);
                });
        var engine = FeatureDagEngine.init(CONFIG, online().onlineSequenceFusion(true)
                .addFusionExtension(plugin).build());
        assertTrue(engine.describePhysicalPlan().contains("executor=SPECIALIZED/external-count "));
        assertFalse(engine.describePhysicalPlan().contains("executor=SPECIALIZED/sequence-match "));
        var seq = new ArrayList<>(List.of("a", "a"));
        var request = OnlineGenerateRequest.borrowed("r", Map.of("seq", seq),
                List.of(Map.of("key", List.of("a")), Map.of()));
        for (int i = 0; i < 2; i++) {
            var rows = engine.generate(request).candidateFeatureValues();
            assertEquals(List.of(2), rows.getFirst().get("n"));
            assertEquals(List.of(-9), rows.getLast().get("n"));
        }
        seq.clear();
        assertEquals(List.of("a", "a"), retained.get());
        assertEquals(2, calls.get());
        assertFalse(FeatureDagEngine.init(CONFIG, online().build()).describePhysicalPlan().contains("SPECIALIZED/"));
    }

    @Test
    public void explicitExtensionsAreImmutableAndIndependentOfTheBuiltInFlag() {
        var list = new ArrayList<>(List.of(new SequenceMatchFusion()));
        var builder = online().fusionExtensions(list);
        var options = builder.build();
        list.clear();
        builder.fusionExtensions(null);
        assertTrue(builder.build().fusionExtensions().isEmpty());
        assertEquals(1, options.fusionExtensions().size());
        assertThrows(UnsupportedOperationException.class, () -> options.fusionExtensions().clear());
        assertThrows(NullPointerException.class, () -> builder.addFusionExtension(null));
        assertFalse(options.onlineSequenceFusion());
        assertTrue(FeatureDagEngine.init(CONFIG, options).describePhysicalPlan().contains("matchMode=FREQUENCY"));
    }

    @Test
    public void rejectsDuplicateExecutorAndRuleIds() {
        rejects(new SequenceMatchFusion(), "Physical executor already registered");
        rejects(new Extension("second", List.of(new SequenceFrequencyRule()), new SequenceMatchExecutor()),
                "Physical rewrite rule already registered");
    }

    @Test
    public void rejectsMalformedExtensionsBeforeServing() {
        var impl = new SequenceMatchExecutor();
        rejects(new Extension("empty", List.of(), impl), "No fusion rules");
        rejects(new Extension(" ", List.of(new SequenceFrequencyRule()), impl), "executorId");
        rejects(new Extension("custom", List.of(new CountRule(" ", 1, "custom")), impl), "ruleId");
        rejects(new Extension("custom", List.of(new CountRule("bad", 1, PhysicalExecutorIds.SEQUENCE_MATCH)), impl),
                "expected executor custom");
        rejects(new Extension("custom", List.of(new CountRule("new", 1, "custom")), null), "executor");
    }

    private static void rejects(FusionExtension extension, String expected) {
        var ex = assertThrows(FeatureDagInitializationException.class, () -> FeatureDagEngine.init(CONFIG,
                online().onlineSequenceFusion(true).addFusionExtension(extension).build()));
        assertTrue(ex.getMessage(), ex.getMessage().contains(expected));
    }
}
