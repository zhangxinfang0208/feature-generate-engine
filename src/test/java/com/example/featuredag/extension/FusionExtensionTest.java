package com.example.featuredag.extension;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.FeatureDagInitializationException;
import com.example.featuredag.api.FusionExtension;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.api.SequenceMatchFusion;
import com.example.featuredag.internal.Jdk8Compat;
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
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** 仅依赖公开接口，模拟业务工程复用已有子图匹配能力并注册自己的执行器。 */
public class FusionExtensionTest {
    private static final String CONFIG = ""
            + "{\"feature_set_name\":\"custom\",\"version\":\"1\",\"features\":[\n"
            + "  {\"name\":\"seq\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"key\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"name\":\"n\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"get_seq_length(find_indices(seq,key))\",\"dft\":-9}\n"
            + "]}\n";

    private static final class Extension implements FusionExtension {
        private final String executorId;
        private final List<PhysicalRewriteRule> rules;
        private final PhysicalExecutor executor;

        private Extension(
                String executorId,
                List<PhysicalRewriteRule> rules,
                PhysicalExecutor executor) {
            this.executorId = executorId;
            this.rules = rules;
            this.executor = executor;
        }

        @Override
        public String executorId() { return executorId; }

        @Override
        public List<PhysicalRewriteRule> rules() { return rules; }

        @Override
        public PhysicalExecutor executor() { return executor; }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Extension)) return false;
            Extension that = (Extension) other;
            return Objects.equals(executorId, that.executorId)
                    && Objects.equals(rules, that.rules)
                    && Objects.equals(executor, that.executor);
        }

        @Override
        public int hashCode() {
            return Objects.hash(executorId, rules, executor);
        }

        @Override
        public String toString() {
            return "Extension[executorId=" + executorId
                    + ", rules=" + rules
                    + ", executor=" + executor + "]";
        }
    }

    private static final class CountRule implements PhysicalRewriteRule {
        private final String ruleId;
        private final int priority;
        private final String target;

        private CountRule(String ruleId, int priority, String target) {
            this.ruleId = ruleId;
            this.priority = priority;
            this.target = target;
        }

        @Override
        public String ruleId() { return ruleId; }

        @Override
        public int priority() { return priority; }

        public String target() { return target; }

        @Override
        public Optional<PhysicalRewrite> match(OptimizedLogicalPlan plan, String root, ExecutionEnvironment env,
                OperatorRegistry operators) {
            return new SequenceFrequencyRule().match(plan, root, env, operators)
                    .map(r -> new PhysicalRewrite(ruleId, priority, r.estimatedBenefit(), root,
                            r.consumedNodeIds(), r.externalInputNodeIds(), target, r.executionStage(),
                            r.executionMode(), r.cachePolicy(), r.materializationPolicy(),
                            r.failureRecoverySupported(), r.executorConfig()));
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof CountRule)) return false;
            CountRule that = (CountRule) other;
            return priority == that.priority
                    && Objects.equals(ruleId, that.ruleId)
                    && Objects.equals(target, that.target);
        }

        @Override
        public int hashCode() {
            return Objects.hash(ruleId, priority, target);
        }

        @Override
        public String toString() {
            return "CountRule[ruleId=" + ruleId
                    + ", priority=" + priority
                    + ", target=" + target + "]";
        }
    }

    private static InitOptions.Builder online() {
        return InitOptions.builder().environment(ExecutionEnvironment.ONLINE).propagateMissingInputs(true);
    }

    @Test
    public void externalExecutorWinsByPriorityAndSeesSnapshotsAcrossRequests() {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Object> retained = new AtomicReference<Object>();
        SequenceMatchExecutor count = new SequenceMatchExecutor();
        Extension plugin = new Extension(
                "external-count",
                Jdk8Compat.<PhysicalRewriteRule>listOf(new CountRule("custom", 250, "external-count")),
                (node, context, state) -> {
                    calls.incrementAndGet();
                    retained.set(context.requireSlot(Jdk8Compat.first(node.inputSlots())).raw());
                    assertTrue(context.isMissing(node.outputSlot(), 1));
                    return count.execute(node, context, state);
                });
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, online().onlineSequenceFusion(true)
                .addFusionExtension(plugin).build());
        assertTrue(engine.describePhysicalPlan().contains("executor=SPECIALIZED/external-count "));
        assertFalse(engine.describePhysicalPlan().contains("executor=SPECIALIZED/sequence-match "));
        List<String> seq = new ArrayList<String>(Jdk8Compat.listOf("a", "a"));
        OnlineGenerateRequest request = OnlineGenerateRequest.borrowed(
                "r",
                Jdk8Compat.<String, List<?>>mapOf("seq", seq),
                Jdk8Compat.<Map<String, List<?>>>listOf(
                        Jdk8Compat.<String, List<?>>mapOf("key", Jdk8Compat.listOf("a")),
                        Jdk8Compat.<String, List<?>>mapOf()));
        for (int i = 0; i < 2; i++) {
            List<Map<String, List<?>>> rows = engine.generate(request).candidateFeatureValues();
            assertEquals(Jdk8Compat.listOf(2), Jdk8Compat.first(rows).get("n"));
            assertEquals(Jdk8Compat.listOf(-9), Jdk8Compat.last(rows).get("n"));
        }
        seq.clear();
        assertEquals(Jdk8Compat.listOf("a", "a"), retained.get());
        assertEquals(2, calls.get());
        assertFalse(FeatureDagEngine.init(CONFIG, online().build()).describePhysicalPlan().contains("SPECIALIZED/"));
    }

    @Test
    public void explicitExtensionsAreImmutableAndIndependentOfTheBuiltInFlag() {
        List<FusionExtension> list = new ArrayList<FusionExtension>(
                Jdk8Compat.<FusionExtension>listOf(new SequenceMatchFusion()));
        InitOptions.Builder builder = online().fusionExtensions(list);
        InitOptions options = builder.build();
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
        rejects(new Extension(
                        "second",
                        Jdk8Compat.<PhysicalRewriteRule>listOf(new SequenceFrequencyRule()),
                        new SequenceMatchExecutor()),
                "Physical rewrite rule already registered");
    }

    @Test
    public void rejectsMalformedExtensionsBeforeServing() {
        SequenceMatchExecutor impl = new SequenceMatchExecutor();
        rejects(new Extension("empty", Jdk8Compat.<PhysicalRewriteRule>listOf(), impl), "No fusion rules");
        rejects(new Extension(" ", Jdk8Compat.<PhysicalRewriteRule>listOf(new SequenceFrequencyRule()), impl), "executorId");
        rejects(new Extension("custom", Jdk8Compat.<PhysicalRewriteRule>listOf(new CountRule(" ", 1, "custom")), impl), "ruleId");
        rejects(new Extension(
                        "custom",
                        Jdk8Compat.<PhysicalRewriteRule>listOf(new CountRule("bad", 1, PhysicalExecutorIds.SEQUENCE_MATCH)),
                        impl),
                "expected executor custom");
        rejects(new Extension("custom", Jdk8Compat.<PhysicalRewriteRule>listOf(new CountRule("new", 1, "custom")), null), "executor");
    }

    private static void rejects(FusionExtension extension, String expected) {
        FeatureDagInitializationException ex = assertThrows(
                FeatureDagInitializationException.class,
                () -> FeatureDagEngine.init(
                        CONFIG,
                        online().onlineSequenceFusion(true).addFusionExtension(extension).build()));
        assertTrue(ex.getMessage(), ex.getMessage().contains(expected));
    }
}
