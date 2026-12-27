package com.example.featuredag.api;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.definition.FeatureRole;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.ExecutionContext;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class OnlineColumnarInputTest {
    private static final List<String> IDS = Jdk8Compat.listOf("item_001", "item_002");
    private static final String CONFIG = "{\"feature_set_name\":\"columnar-test\",\"version\":\"1\",\"features\":[\n"
            + "  {\"name\":\"history\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"price\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"entity_scopes\":[\"ITEM\"],\"dft\":7},\n"
            + "  {\"name\":\"category\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"],\"dft\":\"UNKNOWN\"},\n"
            + "  {\"name\":\"tags\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"name\":\"total\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"add(price,1)\"},\n"
            + "  {\"name\":\"category_out\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\"expression\":\"lower(category)\"},\n"
            + "  {\"name\":\"picked\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"slice_by_indices(history,find_indices(history,price))\"},\n"
            + "  {\"name\":\"first\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"first_element(tags)\",\"dft\":-1},\n"
            + "  {\"name\":\"tags_out\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"tags\"},\n"
            + "  {\"name\":\"history_out\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"history\"}\n"
            + "]}\n";

    private static FeatureDagEngine engine() {
        return FeatureDagEngine.init(CONFIG, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).planId("columnar-test").build());
    }

    private static Map<String, List<?>> shared() {
        return Jdk8Compat.<String, List<?>>mapOf("history", Jdk8Compat.listOf(1, 2, 1, 7));
    }

    private static Map<String, List<?>> columns() {
        return Jdk8Compat.<String, List<?>>mapOf(
                "price", Jdk8Compat.listOf(1, 2),
                "category", Jdk8Compat.listOf("BOOK", "MUSIC"),
                "tags", Jdk8Compat.<List<?>>listOf(Jdk8Compat.listOf(10, 20), Jdk8Compat.<Integer>listOf()));
    }

    private static List<Map<String, List<?>>> rows() {
        return Jdk8Compat.<Map<String, List<?>>>listOf(
                Jdk8Compat.<String, List<?>>mapOf(
                        "price", Jdk8Compat.listOf(1),
                        "category", Jdk8Compat.listOf("BOOK"),
                        "tags", Jdk8Compat.listOf(10, 20)),
                Jdk8Compat.<String, List<?>>mapOf(
                        "price", Jdk8Compat.listOf(2),
                        "category", Jdk8Compat.listOf("MUSIC"),
                        "tags", Jdk8Compat.<Integer>listOf()));
    }

    @Test
    public void scalarSequenceSharedAndNativeBatchResultsMatchExistingEntry() {
        FeatureDagEngine engine = engine();
        GenerateResult expected = engine.generate(OnlineGenerateRequest.borrowed("rows", shared(), rows()));
        for (OnlineColumnarGenerateRequest request : Jdk8Compat.listOf(
                new OnlineColumnarGenerateRequest("snapshot", shared(), IDS, columns()),
                OnlineColumnarGenerateRequest.borrowed("borrowed", shared(), IDS, columns()))) {
            GenerateResult actual = engine.generateColumnar(request);
            assertEquals(expected.featureValues(), actual.featureValues());
            assertEquals(expected.candidateFeatureValues(), actual.candidateFeatureValues());
            assertEquals(request.executionId(), actual.executionId());
            assertEquals(Jdk8Compat.listOf(2L), actual.candidateFeatureValues().get(0).get("total"));
            assertEquals(Jdk8Compat.listOf("music"), actual.candidateFeatureValues().get(1).get("category_out"));
            assertEquals(Jdk8Compat.listOf(1, 1), actual.candidateFeatureValues().get(0).get("picked"));
            assertEquals(Jdk8Compat.listOf(-1), actual.candidateFeatureValues().get(1).get("first"));
            assertEquals(Jdk8Compat.<Object>listOf(), actual.candidateFeatureValues().get(1).get("tags_out"));
        }
    }

    @Test
    public void nullCellsMatchMissingRowKeysAndUseSourceDefaults() {
        FeatureDagEngine engine = engine();
        Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>(columns());
        columns.put("price", Arrays.asList(null, 2));
        columns.put("category", Arrays.asList("BOOK", null));
        List<Map<String, List<?>>> rows = Jdk8Compat.<Map<String, List<?>>>listOf(
                Jdk8Compat.<String, List<?>>mapOf(
                        "category", Jdk8Compat.listOf("BOOK"), "tags", Jdk8Compat.listOf(10, 20)),
                Jdk8Compat.<String, List<?>>mapOf(
                        "price", Jdk8Compat.listOf(2), "tags", Jdk8Compat.<Integer>listOf()));
        GenerateResult actual = engine.generateColumnar(
                OnlineColumnarGenerateRequest.borrowed("nulls", shared(), IDS, columns));
        GenerateResult expected = engine.generate(new OnlineGenerateRequest("rows", shared(), rows));
        assertEquals(expected.candidateFeatureValues(), actual.candidateFeatureValues());
        assertEquals(Jdk8Compat.listOf(8L), actual.candidateFeatureValues().get(0).get("total"));
        assertEquals(Jdk8Compat.listOf("unknown"), actual.candidateFeatureValues().get(1).get("category_out"));
    }

    @Test
    public void absentColumnsStillPreserveCandidateCountAndDefaults() {
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE)
                .targetFeatures(Jdk8Compat.setOf("total", "category_out")).build());
        GenerateResult actual = engine.generateColumnar(new OnlineColumnarGenerateRequest(
                "defaults", Jdk8Compat.<String, List<?>>mapOf(), IDS, Jdk8Compat.<String, List<?>>mapOf()));
        assertEquals(2, actual.candidateFeatureValues().size());
        for (Map<String, List<?>> row : actual.candidateFeatureValues()) {
            assertEquals(Jdk8Compat.listOf(8L), row.get("total"));
            assertEquals(Jdk8Compat.listOf("unknown"), row.get("category_out"));
        }
    }

    @Test
    public void missingRequiredCellFailsWithCandidateIndexInsteadOfDerivedFallback() {
        Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>(columns());
        columns.put("tags", Arrays.<List<?>>asList(Jdk8Compat.listOf(10), null));
        FeatureGenerationException error = assertThrows(FeatureGenerationException.class,
                () -> engine().generateColumnar(OnlineColumnarGenerateRequest.borrowed("missing", shared(), IDS, columns)));
        assertTrue(error.getMessage(), error.getMessage().contains("tags"));
        assertTrue(error.getMessage(), error.getMessage().contains("candidate 1"));
    }

    @Test
    public void zeroCandidatesAndSharedOnlyPlansMatchExistingEntry() {
        FeatureDagEngine engine = engine();
        GenerateResult actual = engine.generateColumnar(new OnlineColumnarGenerateRequest(
                "empty", shared(), Jdk8Compat.<String>listOf(), Jdk8Compat.<String, List<?>>mapOf()));
        GenerateResult expected = engine.generate(new OnlineGenerateRequest(
                "rows", shared(), Jdk8Compat.<Map<String, List<?>>>listOf()));
        assertEquals(expected.featureValues(), actual.featureValues());
        assertTrue(actual.candidateFeatureValues().isEmpty());
        FeatureDagEngine sharedOnly = FeatureDagEngine.init(CONFIG, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).targetFeatures(Jdk8Compat.setOf("history_out")).build());
        GenerateResult result = sharedOnly.generateColumnar(new OnlineColumnarGenerateRequest(
                "shared", shared(), IDS, Jdk8Compat.<String, List<?>>mapOf()));
        assertEquals(
                Jdk8Compat.<Map<String, List<?>>>listOf(
                        Jdk8Compat.<String, List<?>>mapOf(), Jdk8Compat.<String, List<?>>mapOf()),
                result.candidateFeatureValues());
        assertEquals(shared().get("history"), result.featureValues().get("history_out"));
    }

    @Test
    public void snapshotIsolatesNestedSequencesAndBorrowedOutputsAreDetached() {
        List<Integer> tags = new ArrayList<Integer>(Jdk8Compat.listOf(10, 20));
        List<List<Integer>> tagColumn = new ArrayList<List<Integer>>(
                Jdk8Compat.<List<Integer>>listOf(tags, Jdk8Compat.<Integer>listOf()));
        Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>(columns());
        columns.put("tags", tagColumn);
        List<String> ids = new ArrayList<String>(IDS);
        OnlineColumnarGenerateRequest snapshot = new OnlineColumnarGenerateRequest("snapshot", shared(), ids, columns);
        OnlineColumnarGenerateRequest borrowed = OnlineColumnarGenerateRequest.borrowed("borrowed", shared(), ids, columns);
        assertSame(tagColumn, borrowed.candidateColumns().get("tags"));
        FeatureDagEngine engine = engine();
        GenerateResult actual = engine.generateColumnar(borrowed);
        ids.clear(); tags.clear(); tagColumn.clear(); columns.clear();
        assertEquals(IDS, snapshot.candidateIds());
        assertEquals(IDS, borrowed.candidateIds());
        assertEquals(actual.candidateFeatureValues(), engine.generateColumnar(snapshot).candidateFeatureValues());
        assertEquals(Jdk8Compat.listOf(10, 20), actual.candidateFeatureValues().get(0).get("tags_out"));
        assertThrows(UnsupportedOperationException.class, actual.candidateFeatureValues()::clear);
        assertThrows(UnsupportedOperationException.class, actual.candidateFeatureValues().get(0)::clear);
        assertThrows(UnsupportedOperationException.class, actual.candidateFeatureValues().get(0).get("tags_out")::clear);
        assertThrows(UnsupportedOperationException.class, snapshot.candidateColumns()::clear);
        assertThrows(UnsupportedOperationException.class, ((List<?>) snapshot.candidateColumns().get("tags").get(0))::clear);
    }

    @Test
    public void bigintScalarAndSequenceConversionMatchesRows() {
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG.replace("\"type\":\"INT\"", "\"type\":\"BIGINT\""),
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).build());
        Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>(columns());
        columns.put("price", Jdk8Compat.<Object>listOf(1, 2.0));
        columns.put("tags", Jdk8Compat.<List<?>>listOf(
                Jdk8Compat.<Object>listOf(10L, 20), Jdk8Compat.<Object>listOf()));
        GenerateResult actual = engine.generateColumnar(
                OnlineColumnarGenerateRequest.borrowed("bigint", shared(), IDS, columns));
        GenerateResult expected = engine.generate(new OnlineGenerateRequest("rows", shared(), rows()));
        assertEquals(expected.candidateFeatureValues(), actual.candidateFeatureValues());
        assertEquals(Jdk8Compat.listOf(10L, 20L), actual.candidateFeatureValues().get(0).get("tags_out"));
        columns.put("price", Jdk8Compat.<Object>listOf(1L, 2.5));
        FeatureGenerationException error = assertThrows(FeatureGenerationException.class,
                () -> engine.generateColumnar(OnlineColumnarGenerateRequest.borrowed("bad", shared(), IDS, columns)));
        assertTrue(error.getMessage(), error.getMessage().contains("candidate 1"));
    }

    @Test
    public void eventSequencesPreserveNestedFieldsSnapshotAndOutputIsolation() {
        String config = "{\"feature_set_name\":\"columnar-events\",\"version\":\"1\",\"features\":[\n"
                + "  {\"name\":\"events\",\"definition_type\":\"BASE\",\"type\":\"EVENT_SEQUENCE\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},\n"
                + "  {\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"EVENT_SEQUENCE\",\"value_shape\":\"SEQUENCE\",\"expression\":\"events\"}\n"
                + "]}\n";
        FeatureDagEngine engine = FeatureDagEngine.init(config,
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).build());
        List<String> tags = new ArrayList<String>(Jdk8Compat.listOf("hot"));
        Map<String, Object> event = new LinkedHashMap<String, Object>(
                Jdk8Compat.<String, Object>mapOf("tags", tags, "id", 1));
        Map<String, List<?>> columns = Jdk8Compat.<String, List<?>>mapOf(
                "events", Jdk8Compat.<List<?>>listOf(Jdk8Compat.<Object>listOf(event), Jdk8Compat.<Object>listOf()));
        OnlineColumnarGenerateRequest snapshot = new OnlineColumnarGenerateRequest(
                "events", Jdk8Compat.<String, List<?>>mapOf(), IDS, columns);
        GenerateResult actual = engine.generateColumnar(OnlineColumnarGenerateRequest.borrowed(
                "borrowed", Jdk8Compat.<String, List<?>>mapOf(), IDS, columns));
        GenerateResult expected = engine.generate(new OnlineGenerateRequest("rows", Jdk8Compat.<String, List<?>>mapOf(),
                Jdk8Compat.<Map<String, List<?>>>listOf(
                        Jdk8Compat.<String, List<?>>mapOf("events", Jdk8Compat.<Object>listOf(event)),
                        Jdk8Compat.<String, List<?>>mapOf("events", Jdk8Compat.<Object>listOf()))));
        assertEquals(expected.candidateFeatureValues(), actual.candidateFeatureValues());
        tags.clear(); event.clear();
        assertEquals(expected.candidateFeatureValues(), engine.generateColumnar(snapshot).candidateFeatureValues());
        assertEquals(expected.candidateFeatureValues(), actual.candidateFeatureValues());
        OnlineColumnarGenerateRequest bad = OnlineColumnarGenerateRequest.borrowed(
                "bad",
                Jdk8Compat.<String, List<?>>mapOf(),
                IDS,
                Jdk8Compat.<String, List<?>>mapOf(
                        "events",
                        Jdk8Compat.<List<?>>listOf(
                                Jdk8Compat.<Object>listOf("not an event"),
                                Jdk8Compat.<Object>listOf())));
        assertThrows(FeatureGenerationException.class, () -> engine.generateColumnar(bad));
    }

    @Test
    public void validatesColumnLengthsIdsAndSequenceCellShapes() {
        assertThrows(IllegalArgumentException.class,
                () -> new OnlineColumnarGenerateRequest(
                        "bad", shared(), IDS, Jdk8Compat.<String, List<?>>mapOf("price", Jdk8Compat.listOf(1))));
        assertThrows(IllegalArgumentException.class,
                () -> OnlineColumnarGenerateRequest.borrowed(
                        "bad", shared(), IDS, Jdk8Compat.<String, List<?>>mapOf("price", Jdk8Compat.listOf(1, 2, 3))));
        assertThrows(IllegalArgumentException.class,
                () -> new OnlineColumnarGenerateRequest(
                        " ", Jdk8Compat.<String, List<?>>mapOf(), IDS, Jdk8Compat.<String, List<?>>mapOf()));
        assertThrows(IllegalArgumentException.class,
                () -> new OnlineColumnarGenerateRequest(
                        "bad", Jdk8Compat.<String, List<?>>mapOf(), Jdk8Compat.listOf(" "),
                        Jdk8Compat.<String, List<?>>mapOf()));
        Map<String, List<?>> nullColumn = new LinkedHashMap<String, List<?>>();
        nullColumn.put("price", null);
        assertThrows(NullPointerException.class,
                () -> OnlineColumnarGenerateRequest.borrowed(
                        "bad", Jdk8Compat.<String, List<?>>mapOf(), IDS, nullColumn));
        Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>(columns());
        columns.put("tags", Jdk8Compat.listOf("10^20", "30"));
        FeatureGenerationException error = assertThrows(FeatureGenerationException.class,
                () -> engine().generateColumnar(OnlineColumnarGenerateRequest.borrowed("bad", shared(), IDS, columns)));
        assertTrue(error.getMessage(), error.getMessage().contains("candidate 0"));
    }

    @Test
    public void unusedColumnsAreNotDecodedAndLinkedColumnsKeepOrder() {
        Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>(columns());
        columns.put("price", new LinkedList<Integer>(Jdk8Compat.listOf(1, 2)));
        columns.put("unused", Jdk8Compat.<Object>listOf(new Object(), new Object()));
        FeatureDagEngine engine = engine();
        GenerateResult expected = engine.generate(new OnlineGenerateRequest("rows", shared(), rows()));
        GenerateResult actual = engine.generateColumnar(
                OnlineColumnarGenerateRequest.borrowed("linked", shared(), IDS, columns));
        assertEquals(expected.candidateFeatureValues(), actual.candidateFeatureValues());
    }

    @Test
    public void independentConcurrentRequestsKeepCandidateOrder() throws Exception {
        FeatureDagEngine engine = engine();
        OnlineColumnarGenerateRequest first = OnlineColumnarGenerateRequest.borrowed("a", shared(), IDS, columns());
        Map<String, List<?>> reversed = new LinkedHashMap<String, List<?>>();
        columns().forEach((name, values) -> {
            List<Object> copy = new ArrayList<Object>(values);
            Collections.reverse(copy);
            reversed.put(name, copy);
        });
        List<String> reversedIds = new ArrayList<String>(IDS);
        Collections.reverse(reversedIds);
        OnlineColumnarGenerateRequest second = OnlineColumnarGenerateRequest.borrowed("b", shared(), reversedIds, reversed);
        List<Map<String, List<?>>> expectedFirst = engine.generateColumnar(first).candidateFeatureValues();
        List<Map<String, List<?>>> expectedSecond = new ArrayList<Map<String, List<?>>>(expectedFirst);
        Collections.reverse(expectedSecond);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Void>> tasks = new ArrayList<Callable<Void>>();
            for (int i = 0; i < 24; i++) {
                boolean even = i % 2 == 0;
                tasks.add(() -> {
                    assertEquals(even ? expectedFirst : expectedSecond,
                            engine.generateColumnar(even ? first : second).candidateFeatureValues());
                    return null;
                });
            }
            for (Future<Void> result : pool.invokeAll(tasks)) result.get();
        } finally {
            pool.shutdown();
            try {
                if (!pool.awaitTermination(30, TimeUnit.SECONDS)) {
                    pool.shutdownNow();
                }
            } catch (InterruptedException e) {
                pool.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    public void offlineEngineRejectsTheNewOnlineEntry() {
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, InitOptions.offline("offline"));
        assertThrows(FeatureGenerationException.class,
                () -> engine.generateColumnar(new OnlineColumnarGenerateRequest("bad", shared(), IDS, columns())));
    }

    @Test
    public void observationsReportCountsAndDecodeFailuresForNewEntry() {
        com.example.featuredag.runtime.InMemoryRuntimeObserver observer =
                new com.example.featuredag.runtime.InMemoryRuntimeObserver(4);
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).runtimeObserver(observer).build());
        engine.generateColumnar(OnlineColumnarGenerateRequest.borrowed("observed", shared(), IDS, columns()));
        assertEquals(2, observer.latest().candidateCount());
        assertEquals(1, observer.latest().groupCount());
        assertEquals(com.example.featuredag.runtime.ExecutionStatus.SUCCESS, observer.latest().status());
        Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>(columns());
        columns.put("tags", Jdk8Compat.listOf(1, 2));
        assertThrows(FeatureGenerationException.class,
                () -> engine.generateColumnar(OnlineColumnarGenerateRequest.borrowed("failed", shared(), IDS, columns)));
        assertEquals(com.example.featuredag.runtime.ExecutionPhase.DECODE, observer.latest().failurePhase());
        assertEquals(com.example.featuredag.runtime.ExecutionStatus.FAILED, observer.latest().status());
        assertEquals(2, observer.receivedCount());
    }

    @Test
    public void largeOnlinePlanMatchesIndependentOracleAndExistingEntry() throws Exception {
        com.example.featuredag.performance.LargeOnlineWorkload workload =
                new com.example.featuredag.performance.LargeOnlineWorkload(512, 300, 1);
        FeatureDagEngine engine = workload.engine(false);
        OnlineGenerateRequest rows = workload.request(0);
        Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>();
        for (String name : engine.requiredCandidateInputNames()) {
            List<Object> values = new ArrayList<Object>();
            for (Map<String, List<?>> row : rows.candidates()) values.add(row.get(name).get(0));
            columns.put(name, values);
        }
        List<String> ids = new ArrayList<String>();
        for (int index = 0; index < rows.candidates().size(); index++) ids.add("item_" + index);
        GenerateResult result = engine.generateColumnar(OnlineColumnarGenerateRequest.borrowed(
                "large", rows.sharedValues(), ids, columns));
        assertEquals(engine.generate(rows).candidateFeatureValues(), result.candidateFeatureValues());
        for (int index = 0; index < ids.size(); index++) {
            assertEquals(workload.expected(0, index), result.candidateFeatureValues().get(index));
        }
    }

    @Test
    public void stableSequenceCellsAreBorrowedAndLegacyRowViewsRemainAvailable() {
        FeatureDefinition feature = FeatureDefinition.builder().name("tags").role(FeatureRole.RAW)
                .dataType(DataType.INT).addEntityScope(EntityScope.ITEM).sourceBinding("tags")
                .declaredValueShape(ValueShape.SEQUENCE).build();
        FeatureInputDecoder decoder = FeatureInputDecoder.from(
                new LogicalDagBuilder(new ExpressionParser(), OperatorRegistry.standard())
                        .build(Jdk8Compat.listOf(feature), Jdk8Compat.setOf("tags")));
        List<Integer> sequence = new ArrayList<Integer>(Jdk8Compat.listOf(1, 2));
        Map<String, List<?>> decoded = decoder.decodeOnlineColumnsReadOnly(
                Jdk8Compat.<String, List<?>>mapOf("tags", Arrays.<List<?>>asList(sequence, null)), 2);
        ExecutionContext context = ExecutionContext.onlineColumnarRequestFromOwnedDecodedValues(
                "id", Jdk8Compat.<String, Object>mapOf(), decoded, 2);
        assertEquals(2, context.candidateCount());
        assertEquals(Jdk8Compat.listOf(1, 2), context.candidates().get(0).get("tags"));
        assertFalse(context.candidates().get(1).containsKey("tags"));
        assertEquals(Jdk8Compat.<String, Object>mapOf(), context.candidates().get(1));
        assertEquals(2, context.candidateGroupEnd(0));
        assertEquals(0, context.candidateGroupIndex(1));
        assertThrows(UnsupportedOperationException.class, context.candidates().get(0)::clear);
        List<?> view = (List<?>) decoded.get("tags").get(0);
        assertThrows(UnsupportedOperationException.class, view::clear);
        // 仅在解码器单测中验证视图身份语义；真实执行期间禁止修改借用输入。
        sequence.set(0, 9);
        assertEquals(9, view.get(0));
    }
}
