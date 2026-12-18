package com.example.featuredag.blackbox;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineBatchGenerateRequest;
import com.example.featuredag.api.OnlineBatchGenerateResult;
import com.example.featuredag.api.OnlineRequestGroup;
import com.example.featuredag.blackbox.EndToEndCases.Group;
import com.example.featuredag.blackbox.EndToEndCases.Item;
import com.example.featuredag.operator.BatchDomain;
import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.builtin.InitialBusinessOperators;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.OperatorInvocationKind;
import com.example.featuredag.runtime.RuntimeTraceObserver;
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

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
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

    // 每次调用单独收集，不能让后一次批调用掩盖前一次漏执行或路由不符。
    private static RuntimeTraceObserver collect(List<EndToEndTrace> calls) {
        return (id, plan, result) -> {
            EndToEndTrace trace = new EndToEndTrace();
            trace.onExecutionFinished(id, plan, result);
            calls.add(trace);
        };
    }

    @Test
    public void everyStandardOperatorExecutesInSingleAndBatch() {
        List<EndToEndTrace> calls = new ArrayList<>();
        FeatureDagEngine engine = FeatureDagEngine.init(cases.model, InitOptions.builder()
                .environment(ExecutionEnvironment.OFFLINE).propagateMissingInputs(true)
                .runtimeTraceObserver(collect(calls)).build());
        cases.verifyOffline(engine);
        int rows = 0;
        for (Group group : cases.groups) rows += group.items.size();
        assertEquals(rows + 1, calls.size());
        for (int i = 0; i < rows; i++) {
            EndToEndTrace.assertCoverage("Single/" + i, standardOperators(), calls.get(i).single);
        }
        assertBatch("Offline Batch", calls.get(rows));
    }

    private static void assertBatch(String path, EndToEndTrace trace) {
        EndToEndTrace.assertCoverage(path, standardOperators(), trace.batch.keySet());
        Set<String> nativeOperators = new LinkedHashSet<>();
        for (Map.Entry<String, OperatorInvocationKind> entry : trace.batch.entrySet()) {
            if (entry.getValue() == OperatorInvocationKind.BATCH_NATIVE) nativeOperators.add(entry.getKey());
            else assertEquals(path + "/" + entry.getKey(),
                    OperatorInvocationKind.BATCH_SCALAR_ADAPTER, entry.getValue());
        }
        EndToEndTrace.assertCoverage(path + " native", NativeBatchDispatch.examples().keySet(), nativeOperators);
    }

    @Test
    public void registeredNativeKernelsRunInBothDirectAndBoundDispatch() {
        OperatorRegistry registry = OperatorRegistry.standard();
        for (Map.Entry<String, List<Object>> example : NativeBatchDispatch.examples().entrySet()) {
            OperatorDefinition op = registry.require(example.getKey());
            NativeBatchDispatch.verify(op, example.getValue(), BatchDomain.OFFLINE_ROW);
            NativeBatchDispatch.verify(op, example.getValue(), BatchDomain.ONLINE_CANDIDATE);
        }
    }

    @Test
    public void allCandidateOperatorsExecuteForRowAndColumnInputs() {
        List<EndToEndTrace> calls = new ArrayList<>();
        FeatureDagEngine engine = FeatureDagEngine.init(cases.model, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).fusionEnabled(false)
                .propagateMissingInputs(true).runtimeTraceObserver(collect(calls)).build());
        cases.verifyOnline(engine);
        assertEquals(cases.groups.length + 1, calls.size());
        for (int i = 0; i < cases.groups.length; i++) assertBatch("Online/" + i, calls.get(i));
        assertBatch("Online Batch", calls.get(cases.groups.length));
        calls.clear();
        cases.verifyColumnar(engine);
        assertEquals(2 * cases.groups.length, calls.size());
        for (int i = 0; i < cases.groups.length; i++) {
            assertBatch("Columnar rows/" + i, calls.get(2 * i));
            assertBatch("Columnar columns/" + i, calls.get(2 * i + 1));
        }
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
        Map<String, Object> newEvent = new LinkedHashMap<>();
        newEvent.put("key", "X");
        newEvent.put("value", 4);
        for (int offset : new int[] {0, 32}) {
            Map<String, List<?>> shared = new LinkedHashMap<>();
            for (String name : Arrays.asList("history", "events")) {
                Object filler = "events".equals(name) ? Collections.singletonMap("key", "_") : "_";
                List<Object> padded = new ArrayList<>(Collections.nCopies(64, filler));
                int index = offset;
                for (Object value : sample.shared.get(name)) padded.set(index++, value);
                // 同时改变元素集合和下标。只平移序列无法识别 intersection 错用首组索引。
                if (offset != 0) {
                    if ("history".equals(name)) padded.set(offset + 1, "X");
                    else padded.set(offset, newEvent);
                }
                shared.put(name, padded);
            }
            groups.add(new OnlineRequestGroup("offset-" + offset, shared, rows));
        }
        OnlineBatchGenerateResult result = engine.generateBatch(new OnlineBatchGenerateRequest("indexed", groups));
        assertEquals(2, result.groupResults().size());
        List<Map<String, List<?>>> first = result.groupResults().get(0).candidateFeatureValues();
        assertEquals(rows.size(), first.size());
        for (int i = 0; i < first.size(); i++) {
            Map<String, List<?>> expected = new LinkedHashMap<>(items.get(i).expected);
            expected.keySet().retainAll(targets);
            ExternalGoldenCasesVerifier.assertValues("first/item-" + i, expected, first.get(i));
        }

        // 第二组历史为 A X A C，事件为 X4 C2 A3，查询标签依次为 BAB、XYX、CXA、BAB。
        Object c2 = sample.shared.get("events").get(1);
        Object a3 = sample.shared.get("events").get(2);
        List<Map<String, List<?>>> second = result.groupResults().get(1).candidateFeatureValues();
        assertEquals(rows.size(), second.size());
        for (Map<String, List<?>> row : second) assertEquals(targets, row.keySet());
        assertIndexedRow(second.get(0), emptyList(), Arrays.asList(32, 34), singletonList("A"), singletonList(a3));
        assertIndexedRow(second.get(1), singletonList(33), singletonList(33), singletonList("X"), singletonList(newEvent));
        assertIndexedRow(second.get(2), singletonList(35), Arrays.asList(32, 33, 34, 35),
                Arrays.asList("C", "X", "A"), Arrays.asList(newEvent, c2, a3));
        assertEquals(second.get(0), second.get(3));
    }

    private static void assertIndexedRow(Map<String, List<?>> row, List<Integer> positions,
            List<Integer> any, List<String> common, List<?> events) {
        assertEquals("positions", positions, row.get("positions"));
        assertEquals("any_positions", any, row.get("any_positions"));
        assertEquals("common", common, row.get("common"));
        assertEquals("events_for_tags", events, row.get("events_for_tags"));
    }
}
