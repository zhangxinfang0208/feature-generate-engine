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
import com.example.featuredag.internal.Jdk8Compat;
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
        FeatureDagEngine online = FeatureDagEngine.init(SequenceReuseBenchmark.CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).build());
        FeatureDagEngine offline = FeatureDagEngine.init(SequenceReuseBenchmark.CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.OFFLINE).build());
        List<OnlineRequestGroup> groups = new ArrayList<OnlineRequestGroup>();
        for (int length : new int[] {300, 500}) {
            List<String> history = Jdk8Compat.<String>toList(IntStream.range(0, length)
                    .mapToObj(i -> "k" + (i + length) % 37));
            List<Map<String, Object>> events = Jdk8Compat.<Map<String, Object>>toList(IntStream.range(0, length)
                    .mapToObj(i -> Jdk8Compat.<String, Object>mapOf(
                            "key", history.get(i), "position", Integer.valueOf(i))));
            Map<String, List<?>> shared = Jdk8Compat.<String, List<?>>mapOf(
                    "events", events, "history", history);
            List<Map<String, List<?>>> items = new ArrayList<Map<String, List<?>>>();
            for (int row = 0; row < 12; row++) {
                items.add(Jdk8Compat.<String, List<?>>mapOf(
                        "keys", Jdk8Compat.listOf("k" + row, "absent", "k1", "k" + row)));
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
}
