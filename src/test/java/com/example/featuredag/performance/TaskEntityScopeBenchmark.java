package com.example.featuredag.performance;

import com.example.featuredag.api.*;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** 同一份输入覆盖请求构造、一次完整执行及结果编码；先比较每层结果，再计时。 */
public final class TaskEntityScopeBenchmark {
    private static final String TASK_CONFIG = """
            {"feature_set_name":"task_benchmark","version":"1","features":[
              {"name":"history","definition_type":"BASE","raw_name":"history","type":"INT","value_shape":"SEQUENCE","entity_scopes":["USER"]},
              {"name":"weight","definition_type":"BASE","raw_name":"weight","type":"INT","value_shape":"SCALAR","entity_scopes":["TASK"]},
              {"name":"score","definition_type":"BASE","raw_name":"score","type":"INT","value_shape":"SCALAR","entity_scopes":["ITEM"]},
              {"name":"stat","definition_type":"DERIVED","type":"INT","value_shape":"SCALAR","expression":"count_distinct(history)","output_policy":"OUTPUT"},
              {"name":"factor","definition_type":"DERIVED","type":"INT","value_shape":"SCALAR","expression":"add(stat, weight)","output_policy":"OUTPUT"},
              {"name":"result","definition_type":"DERIVED","type":"INT","value_shape":"SCALAR","expression":"mul(factor, score)","output_policy":"OUTPUT"}]}
            """;
    private static final String TWO_STAGE_SHARED_CONFIG = """
            {"feature_set_name":"task_benchmark_shared","version":"1","features":[
              {"name":"history","definition_type":"BASE","raw_name":"history","type":"INT","value_shape":"SEQUENCE","entity_scopes":["SCENE"]},
              {"name":"stat","definition_type":"DERIVED","type":"INT","value_shape":"SCALAR","expression":"count_distinct(history)","output_policy":"OUTPUT"}]}
            """;
    private static final String TWO_STAGE_TASK_CONFIG = """
            {"feature_set_name":"task_benchmark_task","version":"1","features":[
              {"name":"stat","definition_type":"BASE","raw_name":"stat","type":"INT","value_shape":"SCALAR","entity_scopes":["SCENE"]},
              {"name":"weight","definition_type":"BASE","raw_name":"weight","type":"INT","value_shape":"SCALAR","entity_scopes":["SCENE"]},
              {"name":"score","definition_type":"BASE","raw_name":"score","type":"INT","value_shape":"SCALAR","entity_scopes":["ITEM"]},
              {"name":"factor","definition_type":"DERIVED","type":"INT","value_shape":"SCALAR","expression":"add(stat, weight)","output_policy":"OUTPUT"},
              {"name":"result","definition_type":"DERIVED","type":"INT","value_shape":"SCALAR","expression":"mul(factor, score)","output_policy":"OUTPUT"}]}
            """;

    private static final int WARMUP = 200;
    private static final int SAMPLES = 300;
    private static volatile Object lastResult;

    private TaskEntityScopeBenchmark() {}

    public static void main(String[] args) {
        run("single-100", 1, 100);
        run("ten-1000-total", 10, 100);
        run("single-1000", 1, 1000);
    }

    private record TaskData(String id, Map<String, List<?>> values, List<Map<String, List<?>>> candidates) {}
    private record Fixture(Map<String, List<?>> shared, List<TaskData> tasks) {}

    private static void run(String label, int taskCount, int candidatesPerTask) {
        var modern = engine(TASK_CONFIG, "stat", "factor", "result");
        var old = engine(TASK_CONFIG.replace("TASK", "SCENE"), "stat", "factor", "result");
        var sharedStage = engine(TWO_STAGE_SHARED_CONFIG, "stat");
        var taskStage = engine(TWO_STAGE_TASK_CONFIG, "factor", "result");
        var input = fixture(taskCount, candidatesPerTask);
        verify(old, modern, sharedStage, taskStage, input);
        measure("new-snapshot-" + label, () -> modern.generateTaskBatch(request(input, false)));
        measure("new-borrowed-" + label, () -> modern.generateTaskBatch(request(input, true)));
        measure("old-repeated-snapshot-" + label, () -> oldRepeated(old, input, false));
        measure("old-repeated-borrowed-" + label, () -> oldRepeated(old, input, true));
        measure("old-two-stage-" + label, () -> oldTwoStage(sharedStage, taskStage, input));
    }

    private static FeatureDagEngine engine(String config, String... targets) {
        return FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .planId("task-benchmark").targetFeatures(Set.of(targets)).build());
    }

    private static Fixture fixture(int taskCount, int candidatesPerTask) {
        List<TaskData> tasks = new ArrayList<>(taskCount);
        for (int t = 0; t < taskCount; t++) {
            List<Map<String, List<?>>> candidates = new ArrayList<>(candidatesPerTask);
            for (int i = 0; i < candidatesPerTask; i++) {
                candidates.add(Map.of("score", List.of(i % 9 + 1)));
            }
            tasks.add(new TaskData("task-" + t, Map.of("weight", List.of(t + 10)), candidates));
        }
        return new Fixture(Map.of("history", List.of(1, 2, 1)), tasks);
    }

    private static OnlineTaskBatchGenerateRequest request(Fixture input, boolean borrowed) {
        var tasks = input.tasks().stream()
                .map(t -> new OnlineTaskInput(t.id(), t.values(), t.candidates())).toList();
        var groups = List.of(new OnlineTaskGroupInput("group", input.shared(), tasks));
        return borrowed ? OnlineTaskBatchGenerateRequest.borrowed("batch", groups)
                : new OnlineTaskBatchGenerateRequest("batch", groups);
    }

    private static List<GenerateResult> oldRepeated(FeatureDagEngine old, Fixture input, boolean borrowed) {
        List<GenerateResult> results = new ArrayList<>(input.tasks().size());
        for (TaskData task : input.tasks()) {
            var values = new LinkedHashMap<>(input.shared());
            values.putAll(task.values());
            var request = borrowed ? OnlineGenerateRequest.borrowed(task.id(), values, task.candidates())
                    : new OnlineGenerateRequest(task.id(), values, task.candidates());
            results.add(old.generate(request));
        }
        return results;
    }

    private static OnlineBatchGenerateResult oldTwoStage(
            FeatureDagEngine sharedStage, FeatureDagEngine taskStage, Fixture input) {
        var shared = sharedStage.generate(OnlineGenerateRequest.borrowed("shared", input.shared(), List.of()));
        List<OnlineRequestGroup> groups = new ArrayList<>(input.tasks().size());
        for (TaskData task : input.tasks()) {
            var values = new LinkedHashMap<>(task.values());
            values.put("stat", shared.featureValues().get("stat"));
            groups.add(new OnlineRequestGroup(task.id(), values, task.candidates()));
        }
        return taskStage.generateBatch(new OnlineBatchGenerateRequest("batch", groups));
    }

    private static void verify(FeatureDagEngine old, FeatureDagEngine modern, FeatureDagEngine sharedStage,
                               FeatureDagEngine taskStage, Fixture input) {
        var reference = oldRepeated(old, input, true);
        var twoStage = oldTwoStage(sharedStage, taskStage, input);
        for (boolean borrowed : List.of(false, true)) {
            var group = modern.generateTaskBatch(request(input, borrowed)).groupResults().getFirst();
            for (int i = 0; i < input.tasks().size(); i++) {
                var expected = reference.get(i);
                var split = twoStage.groupResults().get(i);
                var actual = group.taskResults().get(i);
                var features = new LinkedHashMap<>(group.featureValues());
                features.putAll(actual.featureValues());
                if (!features.equals(expected.featureValues()) || !actual.featureValues().equals(split.featureValues())
                        || !actual.candidateFeatureValues().equals(expected.candidateFeatureValues())
                        || !actual.candidateFeatureValues().equals(split.candidateFeatureValues())) {
                    throw new AssertionError("Benchmark output mismatch for task " + i);
                }
            }
        }
    }

    private static void measure(String name, Supplier<?> action) {
        var bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        if (bean == null || !bean.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Thread allocation measurement requires HotSpot");
        }
        if (!bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
        for (int i = 0; i < WARMUP; i++) lastResult = action.get();
        long[] times = new long[SAMPLES];
        long before = bean.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < SAMPLES; i++) {
            long start = System.nanoTime();
            lastResult = action.get();
            times[i] = System.nanoTime() - start;
        }
        long allocated = bean.getCurrentThreadAllocatedBytes() - before;
        Arrays.sort(times);
        System.out.printf("%s p50_ns=%d p99_ns=%d allocated_bytes_per_request=%d%n", name,
                times[(SAMPLES + 1) / 2 - 1], times[(SAMPLES * 99 + 99) / 100 - 1], allocated / SAMPLES);
    }
}
