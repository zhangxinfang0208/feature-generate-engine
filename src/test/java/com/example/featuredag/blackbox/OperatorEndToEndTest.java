package com.example.featuredag.blackbox;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineBatchGenerateRequest;
import com.example.featuredag.api.OnlineBatchGenerateResult;
import com.example.featuredag.api.OnlineRequestGroup;
import com.example.featuredag.blackbox.EndToEndCases.Group;
import com.example.featuredag.blackbox.EndToEndCases.Item;
import com.example.featuredag.operator.BatchKernelKind;
import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.builtin.InitialBusinessOperators;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.OperatorInvocationKind;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;

public class OperatorEndToEndTest {
    private static EndToEndCases cases;

    @BeforeClass
    public static void loadCases() throws IOException {
        cases = new EndToEndCases("catalog", Collections.singletonList("stamp"),
                Arrays.asList("matches", "variety", "first_tag", "day", "key", "all_tags", "average"));
    }

    private static Set<String> standardOperators() {
        Set<String> names = new LinkedHashSet<>();
        for (OperatorDefinition op : InitialBusinessOperators.definitions()) names.add(op.name());
        return names;
    }

    @Test
    public void everyStandardOperatorExecutesInSingleAndBatch() {
        EndToEndTrace trace = new EndToEndTrace();
        FeatureDagEngine engine = FeatureDagEngine.init(cases.model, InitOptions.builder()
                .environment(ExecutionEnvironment.OFFLINE).propagateMissingInputs(true)
                .runtimeTraceObserver(trace).build());
        cases.verifyOffline(engine);
        EndToEndTrace.assertCoverage("Single", standardOperators(), trace.single);
        assertBatch("Offline Batch", trace);
    }

    private static void assertBatch(String path, EndToEndTrace trace) {
        EndToEndTrace.assertCoverage(path, standardOperators(), trace.batch.keySet());
        OperatorRegistry registry = OperatorRegistry.standard();
        for (String name : standardOperators()) {
            OperatorInvocationKind expected = registry.batchKernelKind(name) == BatchKernelKind.NATIVE
                    ? OperatorInvocationKind.BATCH_NATIVE : OperatorInvocationKind.BATCH_SCALAR_ADAPTER;
            assertEquals(path + "/" + name, expected, trace.batch.get(name));
        }
    }

    @Test
    public void allCandidateOperatorsExecuteForRowAndColumnInputs() {
        EndToEndTrace trace = new EndToEndTrace();
        FeatureDagEngine engine = FeatureDagEngine.init(cases.model, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).fusionEnabled(false)
                .propagateMissingInputs(true).runtimeTraceObserver(trace).build());
        cases.verifyOnline(engine);
        assertBatch("Online", trace);
        trace.batch.clear();
        cases.verifyColumnar(engine);
        assertBatch("Columnar", trace);
    }

    @Test
    public void allOperatorsKeepRowGroupAndColumnResultsWithAndWithoutFusion() {
        for (boolean fusion : new boolean[] {false, true}) {
            FeatureDagEngine engine = FeatureDagEngine.init(cases.model, InitOptions.builder()
                    .environment(ExecutionEnvironment.ONLINE).propagateMissingInputs(true)
                    .fusionEnabled(fusion).build());
            cases.verifyOnline(engine);
            cases.verifyColumnar(engine);
        }
    }

    @Test
    public void longSharedHistoryPreservesCandidateOrderAndRebuildsIndexesForNextGroup() {
        Set<String> targets = new LinkedHashSet<>(Arrays.asList(
                "positions", "any_positions", "common", "events_for_tags"));
        FeatureDagEngine engine = FeatureDagEngine.init(cases.model, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).targetFeatures(targets).build());
        Group sample = cases.groups[0];
        // SharedSequenceRun 的索引路径需要连续 4 个候选，源长度至少为 32。
        List<Item> items = Arrays.asList(sample.items.get(0), sample.items.get(1),
                sample.items.get(2), sample.items.get(0));
        List<Map<String, List<?>>> rows = new ArrayList<>();
        for (Item item : items) rows.add(item.input);
        List<OnlineRequestGroup> groups = new ArrayList<>();
        for (int offset : new int[] {0, 32}) {
            Map<String, List<?>> shared = new LinkedHashMap<>();
            for (String name : Arrays.asList("history", "events")) {
                Object filler = "events".equals(name) ? Collections.singletonMap("key", "_") : "_";
                List<Object> padded = new ArrayList<>(Collections.nCopies(64, filler));
                int index = offset;
                for (Object value : sample.shared.get(name)) padded.set(index++, value);
                shared.put(name, padded);
            }
            groups.add(new OnlineRequestGroup("offset-" + offset, shared, rows));
        }
        OnlineBatchGenerateResult result = engine.generateBatch(new OnlineBatchGenerateRequest("indexed", groups));
        assertEquals(2, result.groupResults().size());
        for (int g = 0; g < groups.size(); g++) {
            List<Map<String, List<?>>> actual = result.groupResults().get(g).candidateFeatureValues();
            assertEquals(items.size(), actual.size());
            for (int i = 0; i < items.size(); i++) {
                Map<String, List<?>> expected = new LinkedHashMap<>();
                for (String name : targets) {
                    List<?> values = items.get(i).expected.get(name);
                    if (name.endsWith("positions")) {
                        List<Integer> shifted = new ArrayList<>();
                        for (Object pos : values) shifted.add((Integer) pos + 32 * g);
                        values = shifted;
                    }
                    expected.put(name, values);
                }
                ExternalGoldenCasesVerifier.assertValues("group-" + g + "/item-" + i, expected, actual.get(i));
            }
        }
    }
}
