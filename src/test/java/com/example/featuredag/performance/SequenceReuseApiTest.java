package com.example.featuredag.performance;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineBatchGenerateRequest;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.api.OnlineBatchGenerateRequest;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.api.OnlineRequestGroup;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;

public class SequenceReuseApiTest {
    @Test
    public void groupedOnlineOutputsMatchOfflineSingleAndBatchWithChangingQueries() {
        var online = FeatureDagEngine.init(SequenceReuseBenchmark.CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).build());
        var offline = FeatureDagEngine.init(SequenceReuseBenchmark.CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.OFFLINE).build());
        var groups = new ArrayList<OnlineRequestGroup>();
        for (int length : List.of(300, 500)) {
            List<String> history = IntStream.range(0, length)
                    .mapToObj(i -> "k" + (i + length) % 37).toList();
            var events = IntStream.range(0, length)
                    .mapToObj(i -> Map.of("key", history.get(i), "position", i)).toList();
            Map<String, List<?>> shared = Map.of("events", events, "history", history);
            List<Map<String, List<?>>> items = new ArrayList<>();
            for (int row = 0; row < 12; row++) {
                items.add(Map.of("keys", List.of("k" + row, "absent", "k1", "k" + row)));
            }
            groups.add(new OnlineRequestGroup("g" + length, shared, items));
        }

        var batch = online.generateBatch(new OnlineBatchGenerateRequest("groups", groups));
        for (int g = 0; g < groups.size(); g++) {
            var group = groups.get(g);
            var values = batch.groupResults().get(g).candidateFeatureValues();
            var single = online.generate(new OnlineGenerateRequest("single", group.sharedValues(), group.candidates()));
            assertEquals(single.candidateFeatureValues(), values);
            List<Map<String, List<?>>> rows = new ArrayList<>();
            for (int i = 0; i < values.size(); i++) {
                var row = new HashMap<>(group.sharedValues());
                row.putAll(group.candidates().get(i));
                rows.add(row);
                assertEquals(offline.generate(new OfflineGenerateRequest("row", row)).featureValues(), values.get(i));
            }
            assertEquals(values, offline.generateBatch(new OfflineBatchGenerateRequest("rows", rows)).rows());
        }
    }
}
