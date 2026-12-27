package com.example.featuredag.operator;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class NativePositionEligibilityTest {
    private static final class Probe implements OperatorDefinition, PositionBatchKernel {
        final boolean deterministic;
        final boolean sideEffectFree;
        final boolean views;
        boolean receivedReuse;

        Probe(boolean deterministic, boolean sideEffectFree, boolean views) {
            this.deterministic = deterministic;
            this.sideEffectFree = sideEffectFree;
            this.views = views;
        }

        @Override public String name() { return "native_probe"; }
        @Override public int minArguments() { return 1; }
        @Override public int maxArguments() { return 1; }
        @Override public boolean deterministic() { return deterministic; }
        @Override public boolean sideEffectFree() { return sideEffectFree; }
        @Override public boolean supportsSequenceView() { return views; }
        @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
            OperatorInputMetadata input = inputs.get(0);
            return new OperatorInference(input.outputType(), input.entityScopes(), input.valueShape());
        }
        @Override public Object evaluate(List<Object> arguments) { return arguments.get(0); }
        @Override public BatchOperatorResult evaluateBatch(BatchOperatorCall call, boolean enabled) {
            receivedReuse = enabled;
            return new BatchOperatorResult(call.arguments().get(0));
        }
    }

    @Test public void registryOnlyEnablesReuseForEligibleNativeKernels() {
        BatchLayout layout = new BatchLayout() {
            @Override public BatchDomain domain() { return BatchDomain.ONLINE_CANDIDATE; }
            @Override public int rowCount() { return 2; }
            @Override public int groupIndexAt(int row) { return 0; }
            @Override public int indexInGroupAt(int row) { return row; }
        };
        BatchColumn input = new ListBatchColumn(Arrays.asList("a", "b"));
        BatchOperatorCall call = new BatchOperatorCall(layout, Collections.singletonList(input));
        for (boolean enabled : new boolean[]{false, true}) {
            for (Probe probe : Arrays.asList(new Probe(false, true, true), new Probe(true, false, true),
                    new Probe(true, true, false), new Probe(true, true, true))) {
                OperatorRegistry registry = OperatorRegistry.standard(enabled).register(probe);
                assertEquals(BatchKernelKind.NATIVE, registry.recoveringBatchKernelKind(probe.name()));
                assertSame(input, registry.evaluateBatch(probe.name(), call).values());
                assertEquals(enabled && probe.deterministic && probe.sideEffectFree && probe.views,
                        probe.receivedReuse);
            }
        }
    }
}
