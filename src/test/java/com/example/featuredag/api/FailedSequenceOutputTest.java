package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;

public final class FailedSequenceOutputTest {
    private FeatureDagEngine engine(int defaultValue) {
        String config = String.format(
                "{\"feature_set_name\":\"slice\",\"version\":\"1\",\"features\":[\n"
                        + "  {\"name\":\"values\",\"raw_name\":\"values\",\"type\":\"INT\",\"definition_type\":\"BASE\",\n"
                        + "   \"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
                        + "  {\"name\":\"indices\",\"raw_name\":\"indices\",\"type\":\"INT\",\"definition_type\":\"BASE\",\n"
                        + "   \"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
                        + "  {\"name\":\"selected\",\"store_name\":\"selected\",\"type\":\"INT\",\"definition_type\":\"DERIVED\",\n"
                        + "   \"value_shape\":\"SEQUENCE\",\"expression\":\"slice_by_indices(values, indices)\",\n"
                        + "   \"dft\":%d,\"seq_max_length\":4,\"output_policy\":\"OUTPUT\"},\n"
                        + "  {\"name\":\"selected_length\",\"type\":\"INT\",\"definition_type\":\"DERIVED\",\n"
                        + "   \"value_shape\":\"SCALAR\",\"expression\":\"get_seq_length(selected)\",\"output_policy\":\"OUTPUT\"}]}\n",
                defaultValue);
        return FeatureDagEngine.init(config, InitOptions.offline("slice"));
    }

    private Map<String, List<?>> row(Integer... indices) {
        return Jdk8Compat.<String, List<?>>mapOf(
                "values", Jdk8Compat.listOf(0),
                "indices", Jdk8Compat.<Integer>listOf(indices));
    }

    @Test
    public void singleAndBatchReturnActualLengthAfterFallback() {
        FeatureDagEngine engine = engine(0);
        assertEquals(Jdk8Compat.listOf(0), engine.generate(new OfflineGenerateRequest("bad", row(1)))
                .featureValues().get("selected"));
        List<Map<String, List<?>>> rows = engine.generateBatch(new OfflineBatchGenerateRequest("mixed",
                Jdk8Compat.<Map<String, List<?>>>listOf(row(0), row(1), row()))).rows();
        assertEquals(Jdk8Compat.listOf(0), rows.get(0).get("selected"));
        assertEquals(Jdk8Compat.listOf(0), rows.get(1).get("selected"));
        assertEquals(Jdk8Compat.listOf(0), rows.get(2).get("selected"));
    }

    @Test
    public void downstreamLengthUsesUnpaddedSequenceForFailedAndSuccessfulSelections() {
        FeatureDagEngine engine = engine(0);

        Map<String, List<?>> failed = engine.generate(
                new OfflineGenerateRequest("out-of-bounds", row(1))).featureValues();
        assertEquals(Jdk8Compat.listOf(0), failed.get("selected"));
        assertEquals(Jdk8Compat.listOf(1), failed.get("selected_length"));

        Map<String, List<?>> successful = engine.generate(
                new OfflineGenerateRequest("valid-index", row(0))).featureValues();
        assertEquals(Jdk8Compat.listOf(0), successful.get("selected"));
        assertEquals(Jdk8Compat.listOf(1), successful.get("selected_length"));
    }

    @Test
    public void nonzeroFailureDefaultReturnsOneElement() {
        assertEquals(Jdk8Compat.listOf(9), engine(9)
                .generate(new OfflineGenerateRequest("bad", row(1))).featureValues().get("selected"));
    }
}
