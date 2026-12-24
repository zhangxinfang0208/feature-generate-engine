package com.example.featuredag.api;

import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.*;

public class StandalonePositionReuseTest {
    private static final String MODEL = "{\"feature_set_name\":\"standalone\",\"version\":\"1\",\"features\":["
            + "{\"definition_type\":\"BASE\",\"name\":\"xs\",\"entity_scopes\":[\"USER\"],"
            + "\"type\":\"BIGINT\",\"value_shape\":\"SEQUENCE\"},"
            + "{\"definition_type\":\"BASE\",\"name\":\"idx\",\"entity_scopes\":[\"ITEM\"],"
            + "\"type\":\"INT\",\"value_shape\":\"SEQUENCE\"},"
            + "{\"definition_type\":\"DERIVED\",\"name\":\"out\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\","
            + "\"dft\":-9,\"expression\":\"discrete(max(10,min(slice_by_indices(xs,idx),80)),[10,20,60])\"}]}";

    private static FeatureDagEngine engine(boolean fusion) {
        return FeatureDagEngine.init(MODEL, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .fusionEnabled(fusion).propagateMissingInputs(true).targetFeatures(Collections.singleton("out")).build());
    }

    private static OnlineColumnarGenerateRequest input(long last) {
        Map<String,List<?>> shared = Collections.<String,List<?>>singletonMap("xs", Arrays.asList(5L, 31L, last));
        Map<String,List<?>> columns = Collections.<String,List<?>>singletonMap("idx", Arrays.asList(
                Arrays.asList(2, 0, 2), null, Arrays.asList(1, 3), Arrays.asList(1, 2, 0),
                Collections.emptyList(), Arrays.asList(2, 1, 2)));
        return OnlineColumnarGenerateRequest.borrowed("same", shared, Arrays.asList("a","b","c","d","e","f"), columns);
    }

    private static void check(FeatureDagEngine engine, long last, int bucket) {
        List<?> output = engine.generateColumnarResult(input(last)).candidateFeatureColumns().get("out");
        assertEquals(Arrays.asList(Arrays.asList(bucket, 1, bucket), Collections.singletonList(-9),
                Collections.singletonList(-9), Arrays.asList(2, bucket, 1),
                Collections.emptyList(), Arrays.asList(bucket, 2, bucket)), output);
    }

    @Test public void sameRowsAndDefaultsWithAndWithoutFusion() {
        for (boolean fusion : new boolean[]{false, true}) {
            FeatureDagEngine engine = engine(fusion);
            assertEquals(fusion, engine.describePhysicalPlan().contains("rewriteRuleId=sequence-element-wise"));
            check(engine, 100L, 3);
            check(engine, 15L, 1);
        }
    }

    @Test public void concurrentCallsDoNotShareValuesOnTheSameEngine() throws Exception {
        final FeatureDagEngine engine = engine(false);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Void> first = () -> {
                for (int i = 0; i < 30; i++) check(engine, 100L, 3);
                return null;
            };
            Callable<Void> second = () -> {
                for (int i = 0; i < 30; i++) check(engine, 15L, 1);
                return null;
            };
            for (Future<Void> task : pool.invokeAll(Arrays.asList(first, second))) task.get();
        } finally {
            pool.shutdownNow();
        }
    }
}
