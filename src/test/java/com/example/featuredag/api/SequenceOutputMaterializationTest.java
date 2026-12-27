package com.example.featuredag.api;

import com.example.featuredag.config.FeatureOutputDescriptor;
import com.example.featuredag.definition.*;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.runtime.*;
import org.junit.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class SequenceOutputMaterializationTest {
    @Test
    public void unknownOutputKeepsItsExceptionTypeAndFeatureName() {
        FeatureOutputEncoder encoder = encoder(null);
        NullPointerException error = assertThrows(NullPointerException.class,
                () -> encoder.encodeBatchElement("missing", Jdk8Compat.listOf(1)));
        assertEquals("Unknown output feature: missing", error.getMessage());
    }

    @Test
    public void truncationReadsOnlyTheReturnedPrefix() {
        CountingList input = new CountingList(100_000);
        assertEquals(Jdk8Compat.listOf(0, 1, 2), encoder(3).encodeBatchElement("seq", input));
        assertEquals("Discarded elements should not be materialized", 3, input.reads);
    }

    @Test
    public void scalarWrappedSequenceAlsoReadsOnlyTheReturnedPrefix() {
        CountingList input = new CountingList(100_000);
        assertEquals(Jdk8Compat.listOf(0, 1, 2), encoder(3).encode("seq", new ScalarValue(input)));
        assertEquals(3, input.reads);
    }

    @Test
    public void nestedListsAreFullyMaterializedWithinTheReturnedPrefix() {
        List<Object> nested = new ArrayList<Object>(Arrays.<Object>asList(1, null, 3, 4));
        List<?> result = encoder(1).encodeBatchElement("seq", Jdk8Compat.<Object>listOf(
                Jdk8Compat.<String, Object>mapOf("values", nested), "discard"));
        nested.clear();
        assertEquals(Jdk8Compat.<Map<String, Object>>listOf(
                Jdk8Compat.<String, Object>mapOf("values", Arrays.<Object>asList(1, null, 3, 4))), result);
        assertThrows(UnsupportedOperationException.class, result::clear);
        List<?> nestedResult = (List<?>) ((Map<?, ?>) result.get(0)).get("values");
        assertThrows(UnsupportedOperationException.class, nestedResult::clear);
    }

    @Test
    public void sequenceHandlesPreserveViewOrderAndShortLengths() {
        SequenceBlock block = new SequenceBlock("output-prefix", 1,
                Jdk8Compat.<Map<String, Object>>listOf(
                        Jdk8Compat.<String, Object>mapOf("key", "a"),
                        Jdk8Compat.<String, Object>mapOf("key", "b"),
                        Jdk8Compat.<String, Object>mapOf("key", "a")));
        SequenceView view = SequenceView.filterByColumn(block, "key", "a");
        assertEquals(Jdk8Compat.<Map<String, Object>>listOf(Jdk8Compat.<String, Object>mapOf("key", "a")),
                encoder(1).encode("seq", view));
        assertEquals(Jdk8Compat.<Map<String, Object>>listOf(
                        Jdk8Compat.<String, Object>mapOf("key", "a"),
                        Jdk8Compat.<String, Object>mapOf("key", "a")),
                encoder(3).encode("seq", view));
        assertEquals(Arrays.<Object>asList(1, null), encoder(3).encode("seq",
                new ListSequenceValue("list", Arrays.<Object>asList(1, null))));
        assertEquals(Jdk8Compat.<Object>listOf(), encoder(3).encodeBatchElement("seq", Jdk8Compat.<Object>listOf()));
    }

    @Test
    public void unlimitedEncodingReturnsAnImmutableIndependentResult() {
        List<Object> input = new ArrayList<Object>(Arrays.<Object>asList(1, null, 2));
        List<?> result = encoder(null).encodeBatchElement("seq", input);
        input.clear();
        assertEquals(Arrays.<Object>asList(1, null, 2), result);
        assertThrows(UnsupportedOperationException.class, result::clear);
    }

    @Test
    public void publicApiPreservesUpstreamLengthAcrossSingleAndBatchModes() {
        String config = ""
                + "{\"feature_set_name\":\"bounded-output\",\"version\":\"1\",\"features\":[\n"
                + "  {\"name\":\"raw\",\"raw_name\":\"raw\",\"type\":\"BIGINT\",\"definition_type\":\"BASE\",\n"
                + "   \"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},\n"
                + "  {\"name\":\"seq\",\"type\":\"BIGINT\",\"definition_type\":\"DERIVED\",\"expression\":\"raw\",\n"
                + "   \"value_shape\":\"SEQUENCE\",\"seq_max_length\":2,\"dft\":-1,\"output_policy\":\"OUTPUT\"},\n"
                + "  {\"name\":\"full_length\",\"type\":\"INT\",\"definition_type\":\"DERIVED\",\n"
                + "   \"expression\":\"get_seq_length(seq)\",\"value_shape\":\"SCALAR\",\"output_policy\":\"OUTPUT\"}\n"
                + "]}\n";
        Map<String, List<?>> longRow = Jdk8Compat.<String, List<?>>mapOf(
                "raw", Jdk8Compat.<Number>listOf(1, 2L, 3L, 4L));
        Map<String, List<?>> shortRow = Jdk8Compat.<String, List<?>>mapOf("raw", Jdk8Compat.listOf(9L));
        FeatureDagEngine offline = FeatureDagEngine.init(config, InitOptions.offline("bounded-offline"));
        GenerateResult single = offline.generate(new OfflineGenerateRequest("single", longRow));
        assertEquals(Jdk8Compat.listOf(1L, 2L), single.featureValues().get("seq"));
        assertEquals(Jdk8Compat.listOf(4), single.featureValues().get("full_length"));
        OfflineBatchGenerateResult batch = offline.generateBatch(
                new OfflineBatchGenerateRequest("batch", Jdk8Compat.<Map<String, List<?>>>listOf(longRow, shortRow)));
        assertEquals(single.featureValues(), batch.rows().get(0));
        assertEquals(Jdk8Compat.listOf(9L), batch.rows().get(1).get("seq"));
        assertEquals(Jdk8Compat.listOf(1), batch.rows().get(1).get("full_length"));

        FeatureDagEngine online = FeatureDagEngine.init(config, InitOptions.online("bounded-online"));
        GenerateResult candidates = online.generate(new OnlineGenerateRequest(
                "online", Jdk8Compat.<String, List<?>>mapOf(),
                Jdk8Compat.<Map<String, List<?>>>listOf(longRow, shortRow)));
        assertEquals(batch.rows(), candidates.candidateFeatureValues());
        OnlineBatchGenerateResult groups = online.generateBatch(new OnlineBatchGenerateRequest(
                "groups", Jdk8Compat.listOf(
                        new OnlineRequestGroup("first", Jdk8Compat.<String, List<?>>mapOf(),
                                Jdk8Compat.<Map<String, List<?>>>listOf(longRow, shortRow)),
                        new OnlineRequestGroup("second", Jdk8Compat.<String, List<?>>mapOf(),
                                Jdk8Compat.<Map<String, List<?>>>listOf(shortRow)))));
        assertEquals(batch.rows(), groups.groupResults().get(0).candidateFeatureValues());
        assertEquals(batch.rows().get(1), groups.groupResults().get(1).candidateFeatureValues().get(0));
    }

    @Test
    public void eventSequenceEncodingKeepsAnonymousAndNamedIntermediateValues() {
        String config = ""
                + "{\"feature_set_name\":\"event-prefix\",\"version\":\"1\",\"features\":[\n"
                + "  {\"name\":\"events\",\"raw_name\":\"events\",\"type\":\"EVENT_SEQUENCE\",\"definition_type\":\"BASE\",\n"
                + "   \"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
                + "  {\"name\":\"selected\",\"type\":\"EVENT_SEQUENCE\",\"definition_type\":\"DERIVED\",\n"
                + "   \"expression\":\"slice_by_indices(events, [2, 0])\",\"value_shape\":\"SEQUENCE\",\n"
                + "   \"output_policy\":\"INTERNAL_ONLY\"},\n"
                + "  {\"name\":\"named\",\"type\":\"EVENT_SEQUENCE\",\"definition_type\":\"DERIVED\",\n"
                + "   \"expression\":\"selected\",\"value_shape\":\"SEQUENCE\",\"seq_max_length\":1,\"output_policy\":\"OUTPUT\"},\n"
                + "  {\"name\":\"anonymous\",\"type\":\"EVENT_SEQUENCE\",\"definition_type\":\"DERIVED\",\n"
                + "   \"expression\":\"slice_by_indices(slice_by_indices(events, [2, 0]), [0, 1])\",\n"
                + "   \"value_shape\":\"SEQUENCE\",\"seq_max_length\":1,\"output_policy\":\"OUTPUT\"},\n"
                + "  {\"name\":\"size\",\"type\":\"INT\",\"definition_type\":\"DERIVED\",\n"
                + "   \"expression\":\"get_seq_length(selected)\",\"value_shape\":\"SCALAR\",\"output_policy\":\"OUTPUT\"}\n"
                + "]}\n";
        Map<String, List<?>> input = Jdk8Compat.<String, List<?>>mapOf("events",
                Jdk8Compat.<Map<String, Object>>listOf(
                        Jdk8Compat.<String, Object>mapOf("key", "a"),
                        Jdk8Compat.<String, Object>mapOf("key", "b"),
                        Jdk8Compat.<String, Object>mapOf("key", "c", "tags", Jdk8Compat.listOf(1, 2, 3))));
        FeatureDagEngine engine = FeatureDagEngine.init(config, InitOptions.offline("events-offline"));
        Map<String, List<?>> single = engine.generate(new OfflineGenerateRequest("single", input)).featureValues();
        assertEquals(Jdk8Compat.<Map<String, Object>>listOf(
                Jdk8Compat.<String, Object>mapOf("key", "c", "tags", Jdk8Compat.listOf(1, 2, 3))), single.get("named"));
        assertEquals(single.get("named"), single.get("anonymous"));
        assertEquals(Jdk8Compat.listOf(2), single.get("size"));
        assertEquals(Jdk8Compat.<Map<String, List<?>>>listOf(single, single), engine.generateBatch(
                new OfflineBatchGenerateRequest("batch", Jdk8Compat.<Map<String, List<?>>>listOf(input, input))).rows());
    }

    private static FeatureOutputEncoder encoder(Integer limit) {
        FeatureDefinition source = FeatureDefinition.builder().name("seq").role(FeatureRole.RAW)
                .dataType(DataType.INT).addEntityScope(EntityScope.USER).sourceBinding("seq")
                .declaredValueShape(ValueShape.SEQUENCE).build();
        return FeatureOutputEncoder.from(new LogicalDagBuilder(new ExpressionParser(), OperatorRegistry.standard())
                .build(Jdk8Compat.listOf(source), Jdk8Compat.setOf("seq")),
                Jdk8Compat.listOf(new FeatureOutputDescriptor("seq", "seq", 0, 0, limit)));
    }

    private static final class CountingList extends AbstractList<Integer> {
        private final int size;
        private int reads;
        private CountingList(int size) { this.size = size; }
        @Override public int size() { return size; }
        @Override public Integer get(int index) {
            Jdk8Compat.checkIndex(index, size);
            reads++;
            return index;
        }
    }
}
