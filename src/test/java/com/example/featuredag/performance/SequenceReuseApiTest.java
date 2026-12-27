package com.example.featuredag.performance;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineBatchGenerateRequest;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.api.OnlineBatchGenerateRequest;
import com.example.featuredag.api.OnlineBatchGenerateResult;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.api.OnlineRequestGroup;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;

public class SequenceReuseApiTest {
    @Test
    public void groupedOnlineOutputsMatchOfflineSingleAndBatchWithChangingQueries() {
        FeatureDagEngine online = FeatureDagEngine.init(SequenceReuseBenchmark.CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).build());
        FeatureDagEngine offline = FeatureDagEngine.init(SequenceReuseBenchmark.CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.OFFLINE).build());
        List<OnlineRequestGroup> groups = new ArrayList<OnlineRequestGroup>();
        for (int length : new int[] {300, 500}) {
            List<String> history = Collections.unmodifiableList(IntStream.range(0, length)
                    .mapToObj(i -> "k" + (i + length) % 37)
                    .collect(Collectors.<String>toList()));
            List<Map<String, Object>> events = Collections.unmodifiableList(IntStream.range(0, length)
                    .mapToObj(i -> mapOf2("key", (Object) history.get(i), "position", Integer.valueOf(i)))
                    .collect(Collectors.<Map<String, Object>>toList()));
            Map<String, List<?>> shared = mapOf2("events", (List<?>) events, "history", (List<?>) history);
            List<Map<String, List<?>>> items = new ArrayList<Map<String, List<?>>>();
            for (int row = 0; row < 12; row++) {
                items.add(Collections.<String, List<?>>singletonMap(
                        "keys", Arrays.asList("k" + row, "absent", "k1", "k" + row)));
            }
            groups.add(new OnlineRequestGroup("g" + length, shared, items));
        }

        OnlineBatchGenerateResult batch = online.generateBatch(new OnlineBatchGenerateRequest("groups", groups));
        for (int g = 0; g < groups.size(); g++) {
            OnlineRequestGroup group = groups.get(g);
            List<Map<String, List<?>>> values = batch.groupResults().get(g).candidateFeatureValues();
            GenerateResult single = online.generate(new OnlineGenerateRequest("single", group.sharedValues(), group.candidates()));
            assertEquals(single.candidateFeatureValues(), values);
            List<Map<String, List<?>>> rows = new ArrayList<Map<String, List<?>>>();
            for (int i = 0; i < values.size(); i++) {
                Map<String, List<?>> row = new HashMap<String, List<?>>(group.sharedValues());
                row.putAll(group.candidates().get(i));
                rows.add(row);
                assertEquals(offline.generate(new OfflineGenerateRequest("row", row)).featureValues(), values.get(i));
            }
            assertEquals(values, offline.generateBatch(new OfflineBatchGenerateRequest("rows", rows)).rows());
        }
    }

    private static <K, V> Map<K, V> mapOf2(K k1, V v1, K k2, V v2) {
        Map<K, V> map = new LinkedHashMap<K, V>(4);
        map.put(k1, v1);
        map.put(k2, v2);
        return Collections.unmodifiableMap(map);
    }
}
