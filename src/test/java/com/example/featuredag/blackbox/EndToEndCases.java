package com.example.featuredag.blackbox;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.OfflineBatchGenerateRequest;
import com.example.featuredag.api.OfflineBatchGenerateResult;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.api.OnlineBatchGenerateRequest;
import com.example.featuredag.api.OnlineBatchGenerateResult;
import com.example.featuredag.api.OnlineColumnarGenerateRequest;
import com.example.featuredag.api.OnlineColumnarGenerateResult;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.api.OnlineRequestGroup;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.example.featuredag.blackbox.ExternalGoldenCasesVerifier.assertValues;
import static org.junit.Assert.*;

/** 把同一组手算样例交给各入口。标量列的形状独立声明，单元素序列不能误拆成标量。 */
final class EndToEndCases {
    static final Path DATA = Paths.get("src/test/resources/external-golden-cases");
    final Path model;
    final Group[] groups;
    private final Set<String> scalarInputs;
    private final Set<String> scalarOutputs;
    private final Set<String> inputNames = new LinkedHashSet<>();
    private final Set<String> outputNames = new LinkedHashSet<>();

    static EndToEndCases fusion() throws IOException {
        return new EndToEndCases("fusion", Arrays.asList("k", "other"),
                Arrays.asList("frequency", "present", "first", "joint_count"));
    }

    EndToEndCases(String name, List<String> scalarInputs, List<String> scalarOutputs) throws IOException {
        this.scalarInputs = new LinkedHashSet<>(scalarInputs);
        this.scalarOutputs = new LinkedHashSet<>(scalarOutputs);
        model = DATA.resolve(name + "-model-feature-set.json");
        groups = new ObjectMapper().readValue(DATA.resolve(name + "-cases.json").toFile(), Group[].class);
        for (Group group : groups) {
            for (Item item : group.items) {
                inputNames.addAll(item.input.keySet());
                outputNames.addAll(item.expected.keySet());
            }
        }
        assertFalse(name + " has no expected candidate outputs", outputNames.isEmpty());
    }

    public static class Group {
        public String id;
        public Map<String, List<?>> shared;
        public Map<String, List<?>> expectedShared;
        public List<Item> items;

        List<Map<String, List<?>>> rows() {
            List<Map<String, List<?>>> rows = new ArrayList<>();
            for (Item item : items) rows.add(item.input);
            return rows;
        }
    }

    public static class Item {
        public String id;
        public Map<String, List<?>> input;
        public Map<String, List<?>> expected;
    }

    void verifyOffline(FeatureDagEngine engine) {
        List<Map<String, List<?>>> inputs = new ArrayList<>();
        List<Map<String, List<?>>> expected = new ArrayList<>();
        for (Group group : groups) {
            for (Item item : group.items) {
                String id = group.id + "/" + inputs.size() + "/" + item.id;
                Map<String, List<?>> row = merge(group.shared, item.input);
                Map<String, List<?>> values = merge(group.expectedShared, item.expected);
                GenerateResult result = engine.generate(new OfflineGenerateRequest(id, row));
                assertEquals(id, result.executionId());
                assertValues("single/" + id, values, result.featureValues());
                inputs.add(row);
                expected.add(values);
            }
        }

        assertFalse("No candidates", inputs.isEmpty());
        OfflineBatchGenerateResult batch = engine.generateBatch(new OfflineBatchGenerateRequest("offline", inputs));
        assertEquals("offline", batch.executionId());
        assertEquals(expected.size(), batch.rows().size());
        for (int i = 0; i < expected.size(); i++) {
            assertValues("offline/row[" + i + "]", expected.get(i), batch.rows().get(i));
        }
    }

    void verifyOnline(FeatureDagEngine engine) {
        List<OnlineRequestGroup> requests = new ArrayList<>();
        for (Group group : groups) {
            List<Map<String, List<?>>> rows = group.rows();
            assertRows("online", group, engine.generate(new OnlineGenerateRequest(group.id, group.shared, rows)));
            requests.add(new OnlineRequestGroup(group.id, group.shared, rows));
        }

        OnlineBatchGenerateResult batch = engine.generateBatch(new OnlineBatchGenerateRequest("online-batch", requests));
        assertEquals("online-batch", batch.executionId());
        assertEquals(groups.length, batch.groupResults().size());
        for (int i = 0; i < groups.length; i++) {
            assertRows("batch/group[" + i + "]", groups[i], batch.groupResults().get(i));
        }
    }

    void verifyColumnar(FeatureDagEngine engine) {
        for (Group group : groups) {
            List<String> ids = new ArrayList<>();
            for (Item item : group.items) ids.add(item.id);
            Map<String, List<?>> columns = new LinkedHashMap<>();
            for (String name : inputNames) {
                List<Object> cells = new ArrayList<>();
                for (Item item : group.items) {
                    List<?> values = item.input.get(name);
                    cells.add(values == null ? null : cell(name, values, scalarInputs));
                }
                columns.put(name, cells);
            }
            assertRows("columnar", group, engine.generateColumnar(
                    new OnlineColumnarGenerateRequest(group.id, group.shared, ids, columns)));

            OnlineColumnarGenerateResult result = engine.generateColumnarResult(
                    OnlineColumnarGenerateRequest.borrowed(group.id, group.shared, ids, columns));
            assertEquals(group.id, result.executionId());
            assertEquals(group.id, ids, result.candidateIds());
            assertValues(group.id, group.expectedShared, result.sharedFeatureValues());
            Map<String, List<?>> actual = result.candidateFeatureColumns();
            assertEquals(group.id, outputNames, actual.keySet());
            for (Map.Entry<String, List<?>> column : actual.entrySet()) {
                String name = column.getKey();
                String path = group.id + "/" + name;
                assertEquals(path, group.items.size(), column.getValue().size());
                for (int i = 0; i < group.items.size(); i++) {
                    List<?> cell = group.items.get(i).expected.get(name);
                    assertEquals(path + "[" + i + "]", cell(name, cell, scalarOutputs),
                            column.getValue().get(i));
                }
            }
        }
    }

    private static Object cell(String name, List<?> values, Set<String> scalars) {
        if (!scalars.contains(name)) return values;
        assertEquals(name, 1, values.size());
        return values.get(0);
    }

    private static Map<String, List<?>> merge(Map<String, List<?>> shared, Map<String, List<?>> item) {
        Map<String, List<?>> row = new LinkedHashMap<>(shared);
        row.putAll(item);
        return row;
    }

    static void assertRows(String path, Group group, GenerateResult actual) {
        assertEquals(path, group.id, actual.executionId());
        assertContents(path, group, actual);
    }

    static void assertContents(String path, Group group, GenerateResult actual) {
        path += "/" + group.id;
        assertValues(path, group.expectedShared, actual.featureValues());
        assertEquals(path, group.items.size(), actual.candidateFeatureValues().size());
        for (int i = 0; i < group.items.size(); i++) {
            Item item = group.items.get(i);
            assertValues(path + "/item[" + i + "]/" + item.id, item.expected, actual.candidateFeatureValues().get(i));
        }
    }
}
