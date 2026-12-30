package com.example.featuredag.operator.builtin;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.FeatureGenerationException;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.operator.ElementFailure;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class TimeBucketKernelFailureTest {
    private static final String SINGLE_CONFIG = "{"
            + "\"feature_set_name\":\"time_bucket_failure\",\"version\":\"1\",\"features\":["
            + "{\"name\":\"tag\",\"definition_type\":\"BASE\",\"type\":\"STRING\","
            + "\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"ts\",\"definition_type\":\"BASE\",\"type\":\"INT\","
            + "\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"clock\",\"definition_type\":\"BASE\",\"type\":\"INT\","
            + "\"value_shape\":\"SCALAR\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"target\",\"definition_type\":\"BASE\",\"type\":\"STRING\","
            + "\"value_shape\":\"SCALAR\",\"entity_scopes\":[\"ITEM\"]},"
            + "{\"name\":\"bucket\",\"definition_type\":\"DERIVED\",\"type\":\"BIGINT\","
            + "\"expression\":\"to_bigint(log_base(add(calc_delta_seq("
            + "slice_by_indices(ts,find_indices(tag,target)),clock),1),2,100))\"}"
            + "]}";

    private static final String RELOCATION_CONFIG = "{"
            + "\"feature_set_name\":\"time_bucket_relocation\",\"version\":\"1\",\"features\":["
            + "{\"name\":\"tag1\",\"definition_type\":\"BASE\",\"type\":\"STRING\","
            + "\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"tag2\",\"definition_type\":\"BASE\",\"type\":\"STRING\","
            + "\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"ts\",\"definition_type\":\"BASE\",\"type\":\"INT\","
            + "\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"clock\",\"definition_type\":\"BASE\",\"type\":\"INT\","
            + "\"value_shape\":\"SCALAR\",\"entity_scopes\":[\"USER\"]},"
            + "{\"name\":\"target\",\"definition_type\":\"BASE\",\"type\":\"STRING\","
            + "\"value_shape\":\"SCALAR\",\"entity_scopes\":[\"ITEM\"]},"
            + "{\"name\":\"b1\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"dft\":-1,"
            + "\"expression\":\"get_seq_length(to_bigint(log_base(add(calc_delta_seq("
            + "slice_by_indices(ts,find_indices(tag1,target)),clock),1),2,100)))\"},"
            + "{\"name\":\"b2\",\"definition_type\":\"DERIVED\",\"type\":\"BIGINT\","
            + "\"expression\":\"to_bigint(log_base(add(calc_delta_seq("
            + "slice_by_indices(ts,find_indices(tag2,target)),clock),1),2,100))\"}"
            + "]}";

    @Test
    public void bucketWrapsStageFailuresConsistentlyWithElementWisePath() {
        TimeBucketKernel kernel = new TimeBucketKernel(
                null, Integer.valueOf(1), Integer.valueOf(2), Integer.valueOf(100));

        assertEquals(Long.valueOf(2L), kernel.bucket(Integer.valueOf(7), 10.0, 0));

        Object stage1 = kernel.bucket(Double.valueOf(Double.NaN), 10.0, 2);
        assertTrue(stage1 instanceof ElementFailure);
        ElementFailure deltaFailure = (ElementFailure) stage1;
        assertEquals(1, deltaFailure.stage());
        assertEquals(2, deltaFailure.index());
        assertEquals("calc_delta_seq element at index 2 must be finite", deltaFailure.cause().getMessage());

        TimeBucketKernel overflowKernel = new TimeBucketKernel(
                null, Double.valueOf(Double.MAX_VALUE), Integer.valueOf(2), Integer.valueOf(100));
        Object stage2 = overflowKernel.bucket(Double.valueOf(-Double.MAX_VALUE), 0.0, 3);
        assertTrue(stage2 instanceof ElementFailure);
        ElementFailure addFailure = (ElementFailure) stage2;
        assertEquals(2, addFailure.stage());
        assertEquals(3, addFailure.index());
        assertTrue(addFailure.cause().getMessage().startsWith("add failed at sequence index 3: add overflow"));
        assertNotNull(addFailure.cause().getCause());

        Object stage3 = kernel.bucket(Integer.valueOf(11), 10.0, 1);
        assertTrue(stage3 instanceof ElementFailure);
        ElementFailure logFailure = (ElementFailure) stage3;
        assertEquals(3, logFailure.stage());
        assertEquals(1, logFailure.index());
        assertEquals(
                "log_base failed at sequence index 1: log_base value must be greater than zero",
                logFailure.cause().getMessage());
        assertNotNull(logFailure.cause().getCause());
        assertEquals("log_base value must be greater than zero", logFailure.cause().getCause().getMessage());

        // Verify to_bigint uses the same OperatorSupport.elementFailure wrapping for sequence elements.
        ToBigintOperator toBigint = new ToBigintOperator();
        try {
            toBigint.evaluate(Collections.<Object>singletonList(
                    Arrays.<Object>asList(Double.valueOf(1.0), Double.valueOf(Double.NaN))));
            fail("Expected to_bigint to fail on NaN");
        } catch (IllegalArgumentException expected) {
            assertEquals(
                    "to_bigint failed at sequence index 1: to_bigint requires a finite numeric value",
                    expected.getMessage());
        }
    }

    @Test
    public void fusedTimeBucketMatchesUnfusedErrorAndRelocatesCachedFailureIndex() {
        FeatureDagEngine plain = FeatureDagEngine.init(SINGLE_CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).fusionEnabled(false).build());
        FeatureDagEngine fused = FeatureDagEngine.init(SINGLE_CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).fusionEnabled(true).build());
        assertTrue(fused.describePhysicalPlan().contains("rewriteRuleId=sequence-time-bucket"));

        Map<String, List<?>> shared = new LinkedHashMap<String, List<?>>();
        shared.put("tag", Arrays.asList("a", "a"));
        shared.put("ts", Arrays.asList(Integer.valueOf(7), Integer.valueOf(11)));
        shared.put("clock", Collections.singletonList(Integer.valueOf(10)));
        List<Map<String, List<?>>> candidates = Collections.singletonList(
                Collections.<String, List<?>>singletonMap("target", Collections.singletonList("a")));
        OnlineGenerateRequest request = new OnlineGenerateRequest("req-1", shared, candidates);

        FeatureGenerationException plainError = expectFailure(plain, request);
        FeatureGenerationException fusedError = expectFailure(fused, request);
        String expectedDetail = "log_base failed at sequence index 1: log_base value must be greater than zero";
        assertTrue(plainError.getMessage(), plainError.getMessage().contains(expectedDetail));
        assertTrue(fusedError.getMessage(), fusedError.getMessage().contains(expectedDetail));

        // b1 caches the failure at slice index 1 and falls back via dft; b2 hits the same TIME_BUCKET table
        // with the failing element at slice index 0 and must relocate the message to index 0.
        FeatureDagEngine plainReloc = FeatureDagEngine.init(RELOCATION_CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).fusionEnabled(false).build());
        FeatureDagEngine fusedReloc = FeatureDagEngine.init(RELOCATION_CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).fusionEnabled(true).build());
        assertTrue(fusedReloc.describePhysicalPlan().contains("rewriteRuleId=sequence-time-bucket"));

        Map<String, List<?>> relocShared = new LinkedHashMap<String, List<?>>();
        relocShared.put("tag1", Arrays.asList("a", "a"));
        relocShared.put("tag2", Arrays.asList("b", "a"));
        relocShared.put("ts", Arrays.asList(Integer.valueOf(7), Integer.valueOf(11)));
        relocShared.put("clock", Collections.singletonList(Integer.valueOf(10)));
        OnlineGenerateRequest relocRequest = new OnlineGenerateRequest("req-2", relocShared, candidates);

        FeatureGenerationException plainRelocError = expectFailure(plainReloc, relocRequest);
        FeatureGenerationException fusedRelocError = expectFailure(fusedReloc, relocRequest);
        String relocatedDetail = "log_base failed at sequence index 0: log_base value must be greater than zero";
        assertTrue(plainRelocError.getMessage(), plainRelocError.getMessage().contains(relocatedDetail));
        assertTrue(fusedRelocError.getMessage(), fusedRelocError.getMessage().contains(relocatedDetail));
        assertSame(IllegalArgumentException.class, rootCauseClass(fusedRelocError));
    }

    private static FeatureGenerationException expectFailure(
            FeatureDagEngine engine, OnlineGenerateRequest request) {
        try {
            engine.generate(request);
            fail("Expected FeatureGenerationException");
            return null;
        } catch (FeatureGenerationException error) {
            return error;
        }
    }

    private static Class<?> rootCauseClass(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current.getClass();
    }
}
