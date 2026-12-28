package com.example.featuredag.operator;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.operator.builtin.GroupCountConcatOperator;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class GroupCountConcatOperatorTest {
    @Test
    public void groupsByValueAndPreservesFirstOccurrenceOrder() {
        GroupCountConcatOperator operator = new GroupCountConcatOperator();

        Object result = operator.evaluate(Collections.<Object>singletonList(
                Arrays.asList("creative-a", "creative-b", "creative-a", "creative-c",
                        "creative-b")));

        assertEquals(
                Arrays.asList("creative-a#2", "creative-b#2", "creative-c#1"),
                result);
        assertThrows(UnsupportedOperationException.class, () -> ((List<?>) result).clear());
    }

    @Test
    public void supportsEmptySequenceAndCustomDelimiter() {
        GroupCountConcatOperator operator = new GroupCountConcatOperator();
        Map<String, Object> config = Collections.<String, Object>singletonMap("delimiter", "|");

        assertEquals(
                Collections.emptyList(),
                operator.evaluate(Arrays.<Object>asList(Collections.emptyList(), config)));
        assertEquals(
                Arrays.asList("10|2", "20|1"),
                operator.evaluate(Arrays.<Object>asList(Arrays.asList(10, 20, 10), config)));
    }

    @Test
    public void sortsByCountDescendingAndUsesFirstOccurrenceAsTieBreaker() {
        GroupCountConcatOperator operator = new GroupCountConcatOperator();
        Map<String, Object> config = new LinkedHashMap<String, Object>();
        config.put("delimiter", "#");
        config.put("order", "COUNT_DESC");

        assertEquals(
                Arrays.asList("c2#3", "c1#2", "c3#1", "c4#1"),
                operator.evaluate(Arrays.<Object>asList(
                        Arrays.asList("c1", "c2", "c3", "c2", "c1", "c2", "c4"),
                        config)));
    }

    @Test
    public void acceptsExplicitFirstOccurrenceOrderAndRejectsUnknownOrder() {
        GroupCountConcatOperator operator = new GroupCountConcatOperator();
        Map<String, Object> firstOccurrence = new LinkedHashMap<String, Object>();
        firstOccurrence.put("order", "FIRST_OCCURRENCE");
        assertEquals(
                Arrays.asList("c1#2", "c2#3", "c3#1"),
                operator.evaluate(Arrays.<Object>asList(
                        Arrays.asList("c1", "c2", "c3", "c2", "c1", "c2"),
                        firstOccurrence)));

        Map<String, Object> invalid = new LinkedHashMap<String, Object>();
        invalid.put("order", "COUNT_ASC");
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> operator.evaluate(Arrays.<Object>asList(
                        Collections.singletonList("c1"), invalid)));
        assertTrue(failure.getMessage().contains("COUNT_DESC"));
    }

    @Test
    public void rejectsNonObjectConfigAndStructuredEventElements() {
        GroupCountConcatOperator operator = new GroupCountConcatOperator();

        IllegalArgumentException configFailure = assertThrows(
                IllegalArgumentException.class,
                () -> operator.evaluate(Arrays.<Object>asList(
                        Collections.singletonList("a"), "#")));
        assertTrue(configFailure.getMessage().contains("object config"));

        IllegalArgumentException eventFailure = assertThrows(
                IllegalArgumentException.class,
                () -> operator.evaluate(Collections.<Object>singletonList(
                        Collections.singletonList(
                                Collections.<String, Object>singletonMap("id", "a")))));
        assertTrue(eventFailure.getMessage().contains("event sequence"));
    }

    @Test
    public void usesScalarBatchAdapterWithRowEquivalentResults() {
        OperatorRegistry registry = new OperatorRegistry().register(
                new GroupCountConcatOperator());
        Map<String, Object> config = new LinkedHashMap<String, Object>();
        config.put("delimiter", "#");
        config.put("order", "COUNT_DESC");
        BatchOperatorCall call = new BatchOperatorCall(
                new OfflineLayout(2),
                Arrays.<BatchColumn>asList(
                        new ListBatchColumn(Arrays.<Object>asList(
                                Arrays.asList("a", "b", "b"),
                                Arrays.asList("c", "d", "c"))),
                        new ListBatchColumn(Arrays.<Object>asList(config, config))));

        assertEquals(BatchKernelKind.SCALAR_ADAPTER,
                registry.batchKernelKind("group_count_concat"));
        assertEquals(
                Arrays.asList(
                        Arrays.asList("b#2", "a#1"),
                        Arrays.asList("c#2", "d#1")),
                ((ListBatchColumn) registry.evaluateBatch(
                        "group_count_concat", call).values()).values());
    }

    @Test
    public void executesCategoryFilterAndGroupingThroughStandardRegistry() {
        String configJson = "{\n"
                + "  \"feature_set_name\": \"category_behavior_strength\",\n"
                + "  \"version\": \"1.0\",\n"
                + "  \"features\": [\n"
                + "    {\n"
                + "      \"name\": \"click_app_categories\",\n"
                + "      \"raw_name\": \"click_app_categories\",\n"
                + "      \"type\": \"STRING\",\n"
                + "      \"definition_type\": \"BASE\",\n"
                + "      \"to_use\": true,\n"
                + "      \"entity_scopes\": [\"USER\"],\n"
                + "      \"value_shape\": \"SEQUENCE\",\n"
                + "      \"seq_max_length\": 1024\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"click_ids\",\n"
                + "      \"raw_name\": \"click_ids\",\n"
                + "      \"type\": \"STRING\",\n"
                + "      \"definition_type\": \"BASE\",\n"
                + "      \"to_use\": true,\n"
                + "      \"entity_scopes\": [\"USER\"],\n"
                + "      \"value_shape\": \"SEQUENCE\",\n"
                + "      \"seq_max_length\": 1024\n"
                + "    },\n"
                + "    {\n"
                + "      \"name\": \"ecommerce_click_strength\",\n"
                + "      \"store_name\": \"ecommerce_click_strength\",\n"
                + "      \"type\": \"STRING\",\n"
                + "      \"definition_type\": \"DERIVED\",\n"
                + "      \"expression\": \"group_count_concat(slice_by_indices(click_ids, find_indices(click_app_categories, '电商')), {\\\"delimiter\\\":\\\"#\\\"})\",\n"
                + "      \"output_policy\": \"OUTPUT\",\n"
                + "      \"to_use\": true,\n"
                + "      \"entity_scopes\": [\"USER\"],\n"
                + "      \"value_shape\": \"SEQUENCE\",\n"
                + "      \"seq_max_length\": 2\n"
                + "    }\n"
                + "  ]\n"
                + "}\n";
        InitOptions options = InitOptions.builder()
                .environment(ExecutionEnvironment.OFFLINE)
                .build();
        FeatureDagEngine engine = FeatureDagEngine.init(configJson, options);

        Map<String, List<?>> inputs = new LinkedHashMap<String, List<?>>();
        inputs.put("click_app_categories",
                Arrays.asList("电商", "游戏", "电商", "电商", "工具"));
        inputs.put("click_ids",
                Arrays.asList("creative-a", "creative-x", "creative-a", "creative-b",
                        "creative-y"));
        GenerateResult result = engine.generate(new OfflineGenerateRequest("case-1", inputs));

        assertEquals(
                Arrays.asList("creative-a#2", "creative-b#1"),
                result.featureValues().get("ecommerce_click_strength"));
        assertTrue(OperatorRegistry.standard().find("group_count_concat").isPresent());
    }

    private static final class OfflineLayout implements BatchLayout {
        private final int rowCount;

        private OfflineLayout(int rowCount) {
            this.rowCount = rowCount;
        }

        @Override
        public BatchDomain domain() {
            return BatchDomain.OFFLINE_ROW;
        }

        @Override
        public int rowCount() {
            return rowCount;
        }

        @Override
        public int groupIndexAt(int rowIndex) {
            return -1;
        }

        @Override
        public int indexInGroupAt(int rowIndex) {
            return rowIndex;
        }
    }
}
