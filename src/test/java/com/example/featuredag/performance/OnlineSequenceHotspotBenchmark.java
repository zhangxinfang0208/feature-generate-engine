package com.example.featuredag.performance;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineBatchGenerateRequest;
import com.example.featuredag.api.OnlineBatchGenerateResult;
import com.example.featuredag.api.OnlineRequestGroup;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.lang.management.GarbageCollectorMXBean;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.StringJoiner;
import java.util.Locale;
import java.util.Map;

/** Grouped online generateBatch benchmark. Inputs and the independent output oracle are outside timing. */
public final class OnlineSequenceHotspotBenchmark {
    private static final int GROUPS = 4;
    private static final int ITEMS = 75;
    private static final int HISTORY = 365;
    private static final long NOW = 1_795_900_000L;
    private static final String SELECT = "find_indices(tags,to_bigint(item_tag))";
    private static final String EXPRESSION = "zip_concat(zip_concat(to_bigint(slice_by_indices(ids,IDX)),"
            + "slice_by_indices(tags,IDX)),calc_delta_seq(slice_by_indices(times,IDX),div(now_ms,1000),"
            + "{\\\"divisor\\\":3600,\\\"need_ceil\\\":1}))";
    private static final String CONFIG = String.format(
            "{\"feature_set_name\":\"sequence_hotspots\",\"version\":\"1\",\"features\":[\n"
            + "  {\"definition_type\":\"BASE\",\"name\":\"tags\",\"type\":\"BIGINT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"definition_type\":\"BASE\",\"name\":\"ids\",\"type\":\"BIGINT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"definition_type\":\"BASE\",\"name\":\"times\",\"type\":\"DOUBLE\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"definition_type\":\"BASE\",\"name\":\"now_ms\",\"type\":\"BIGINT\",\"entity_scopes\":[\"SCENE\"]},\n"
            + "  {\"definition_type\":\"BASE\",\"name\":\"item_tag\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"definition_type\":\"DERIVED\",\"name\":\"out\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\n"
            + "   \"expression\":\"%s\",\"dft\":\"fallback\",\"output_policy\":\"OUTPUT\"}]}\n",
            EXPRESSION.replace("IDX", SELECT));

    private static final String HIT_CONFIG =
            "{\"feature_set_name\":\"hit_flags\",\"version\":\"1\",\"features\":[\n"
            + "  {\"definition_type\":\"BASE\",\"name\":\"tags\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"definition_type\":\"BASE\",\"name\":\"a\",\"type\":\"INT\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"definition_type\":\"BASE\",\"name\":\"b\",\"type\":\"INT\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"definition_type\":\"DERIVED\",\"name\":\"out\",\"type\":\"STRING\",\"dft\":\"fallback\",\"output_policy\":\"OUTPUT\",\n"
            + "   \"expression\":\"concat(min(get_seq_length(find_indices(tags,a)),1),min(get_seq_length(find_indices(tags,b)),1),{\\\"delimiter\\\":\\\"_\\\"})\"}]}\n";

    // 相同流水线，将用户创意序列换成带小数的 Double，显式触发 Double → to_bigint。
    private static final String DOUBLE_CONFIG = CONFIG.replace(
            "\"name\":\"ids\",\"type\":\"BIGINT\"", "\"name\":\"ids\",\"type\":\"DOUBLE\"");

    private enum Scenario { CLEAN, MISSING50, INVALID50, HIT_CLEAN, HIT_MISSING50, DOUBLE_CAST, WIDE_ZIP }

    private static final class Fixture {
        private final OnlineBatchGenerateRequest request;
        private final List<List<String>> expected;

        Fixture(OnlineBatchGenerateRequest request, List<List<String>> expected) {
            this.request = request;
            this.expected = expected;
        }

        OnlineBatchGenerateRequest request() {
            return request;
        }

        List<List<String>> expected() {
            return expected;
        }
    }

    // Query tags 0, 1, 2 and 3 have respectively 0, 1, 2 and 16 matches.
    private static long historyTag(int i) {
        if (i == 0) return 1;
        if (i < 3) return 2;
        if (i < 19) return 3;
        return 1000L + i;
    }

    private static Fixture fixture(Scenario scenario, int seed) {
        List<Long> tags = new ArrayList<>();
        List<Number> ids = new ArrayList<>();
        List<Double> times = new ArrayList<>();
        for (int i = 0; i < HISTORY; i++) {
            tags.add(historyTag(i));
            long id = 8_000_000_000L + seed * HISTORY + i;
            if (scenario == Scenario.DOUBLE_CAST) ids.add(id + 0.75);
            else ids.add(id);
            times.add((double) (NOW - i * 901 - seed));
        }
        List<OnlineRequestGroup> groups = new ArrayList<>();
        List<List<String>> expected = new ArrayList<>();
        for (int g = 0; g < GROUPS; g++) {
            long now = NOW + g * 3600L;
            Map<String, List<?>> shared = mapOf4(
                    "tags", tags, "ids", ids, "times", times,
                    "now_ms", Collections.singletonList(Long.valueOf(now * 1000)));
            List<Map<String, List<?>>> items = new ArrayList<>();
            for (int j = 0; j < ITEMS; j++) {
                int row = g * ITEMS + j;
                int tag = (row + seed) % 4;
                boolean bad = (scenario == Scenario.MISSING50 || scenario == Scenario.INVALID50) && ((row / 4 + row % 4 + seed) % 2 == 0);
                if (bad && scenario == Scenario.MISSING50) {
                    items.add(Collections.<String, List<?>>emptyMap());
                } else {
                    items.add(Collections.<String, List<?>>singletonMap(
                            "item_tag", Collections.singletonList(bad ? "bad-ts" : Integer.toString(tag))));
                }
                List<String> values = new ArrayList<>();
                if (bad) {
                    values.add("fallback");
                } else {
                    for (int i = 0; i < HISTORY; i++) {
                        if (tags.get(i) == tag) {
                            values.add(ids.get(i).longValue() + "#" + tag + "#" + Math.ceil((now - times.get(i)) / 3600));
                        }
                    }
                }
                expected.add(values);
            }
            groups.add(new OnlineRequestGroup("task-" + g, shared, items));
        }
        return new Fixture(new OnlineBatchGenerateRequest("request-" + seed, groups), expected);
    }

    private static final int ZIP_COLUMNS = 8;

    private static String wideZipConfig() {
        StringJoiner features = new StringJoiner(",");
        StringJoiner arguments = new StringJoiner(",");
        for (int column = 0; column < ZIP_COLUMNS; column++) {
            String name = "v" + column;
            arguments.add(name);
            features.add(String.format(
                    "{\"definition_type\":\"BASE\",\"name\":\"%s\",\"type\":\"DOUBLE\",\n"
                    + " \"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]}",
                    name));
        }
        features.add(String.format(
                "{\"definition_type\":\"DERIVED\",\"name\":\"out\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\n"
                + " \"expression\":\"zip_concat(%s)\",\"output_policy\":\"OUTPUT\"}",
                arguments));
        return String.format(
                "{\"feature_set_name\":\"wide_zip\",\"version\":\"1\",\"features\":[%s]}",
                features);
    }

    private static Fixture wideZipFixture(int seed) {
        List<OnlineRequestGroup> groups = new ArrayList<>();
        List<List<String>> expected = new ArrayList<>();
        for (int group = 0; group < GROUPS; group++) {
            List<Map<String, List<?>>> items = new ArrayList<>();
            for (int item = 0; item < ITEMS; item++) {
                int row = group * ITEMS + item + seed;
                Map<String, List<?>> inputs = new LinkedHashMap<>();
                StringJoiner first = new StringJoiner("#");
                StringJoiner second = new StringJoiner("#");
                for (int column = 0; column < ZIP_COLUMNS; column++) {
                    double value = 1_795_000_000.125 + row * ZIP_COLUMNS + column;
                    first.add(Double.toString(value));
                    second.add(Double.toString(-value));
                    inputs.put("v" + column, row % 2 == 0
                            ? Collections.singletonList(Double.valueOf(value))
                            : Arrays.asList(Double.valueOf(value), Double.valueOf(-value)));
                }
                items.add(inputs);
                expected.add(row % 2 == 0 ? Collections.singletonList(first.toString())
                        : Arrays.asList(first.toString(), second.toString()));
            }
            groups.add(new OnlineRequestGroup("task-" + group, Collections.<String, List<?>>emptyMap(), items));
        }
        return new Fixture(new OnlineBatchGenerateRequest("zip-" + seed, groups), expected);
    }

    private static Fixture hitFixture(boolean missing, int seed) {
        List<Integer> tags = new ArrayList<>();
        for (int i = 0; i < HISTORY; i++) tags.add(i % 220);
        List<OnlineRequestGroup> groups = new ArrayList<>();
        List<List<String>> expected = new ArrayList<>();
        for (int g = 0; g < GROUPS; g++) {
            List<Map<String, List<?>>> items = new ArrayList<>();
            for (int j = 0; j < ITEMS; j++) {
                int row = g * ITEMS + j + seed;
                int a = row % 270;
                int b = (row * 17) % 270;
                if (missing && row % 2 == 0) {
                    items.add(Collections.<String, List<?>>singletonMap("b", Collections.singletonList(Integer.valueOf(b))));
                    expected.add(Collections.singletonList("fallback"));
                } else {
                    items.add(mapOf2(
                            "a", Collections.singletonList(Integer.valueOf(a)),
                            "b", Collections.singletonList(Integer.valueOf(b))));
                    expected.add(Collections.singletonList((tags.contains(a) ? "1" : "0") + "_" + (tags.contains(b) ? "1" : "0")));
                }
            }
            groups.add(new OnlineRequestGroup("task-" + g, Collections.<String, List<?>>singletonMap("tags", tags), items));
        }
        return new Fixture(new OnlineBatchGenerateRequest("hit-" + seed, groups), expected);
    }

    private static void verify(Fixture fixture, OnlineBatchGenerateResult result) {
        if (result.groupResults().size() != GROUPS) throw new AssertionError("group count");
        for (int g = 0; g < GROUPS; g++) {
            List<Map<String, List<?>>> rows = result.groupResults().get(g).candidateFeatureValues();
            if (rows.size() != ITEMS) throw new AssertionError("candidate count");
            for (int j = 0; j < ITEMS; j++) {
                List<String> expected = fixture.expected().get(g * ITEMS + j);
                if (!expected.equals(rows.get(j).get("out"))) {
                    throw new AssertionError("group " + g + " item " + j + ": expected "
                            + expected + ", got " + rows.get(j));
                }
            }
        }
    }

    public static void main(String[] args) {
        Scenario scenario = Scenario.valueOf(args[0]);
        int warmupSeconds = Integer.parseInt(args[1]);
        int requests = Integer.parseInt(args[2]);
        if (warmupSeconds < 0 || requests < 1) throw new IllegalArgumentException("invalid run length");
        boolean hit = scenario == Scenario.HIT_CLEAN || scenario == Scenario.HIT_MISSING50;
        String config = hit ? HIT_CONFIG : CONFIG;
        if (scenario == Scenario.DOUBLE_CAST) config = DOUBLE_CONFIG;
        if (scenario == Scenario.WIDE_ZIP) config = wideZipConfig();
        FeatureDagEngine engine = FeatureDagEngine.init(config,
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .propagateMissingInputs(true).targetFeatures(Collections.singleton("out")).build());
        List<Fixture> pool = new ArrayList<Fixture>();
        for (int seed = 0; seed < 4; seed++) {
            Fixture fixture;
            if (hit) fixture = hitFixture(scenario == Scenario.HIT_MISSING50, seed);
            else if (scenario == Scenario.WIDE_ZIP) fixture = wideZipFixture(seed);
            else fixture = fixture(scenario, seed);
            verify(fixture, engine.generateBatch(fixture.request()));
            pool.add(fixture);
        }
        long warmUntil = System.nanoTime() + warmupSeconds * 1_000_000_000L;
        for (int i = 0; System.nanoTime() < warmUntil; i++) {
            engine.generateBatch(pool.get(i % pool.size()).request());
        }
        ThreadMXBean bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        bean.setThreadCpuTimeEnabled(true);
        bean.setThreadAllocatedMemoryEnabled(true);
        List<GarbageCollectorMXBean> collectors = ManagementFactory.getGarbageCollectorMXBeans();
        long[] gcCounts = collectors.stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).toArray();
        long[] gcTimes = collectors.stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).toArray();
        long[] latencies = new long[requests];
        long threadId = Thread.currentThread().getId();
        long cpu = bean.getCurrentThreadCpuTime(), allocated = bean.getThreadAllocatedBytes(threadId);
        for (int i = 0; i < requests; i++) {
            long start = System.nanoTime();
            engine.generateBatch(pool.get(i % pool.size()).request());
            latencies[i] = System.nanoTime() - start;
        }
        cpu = bean.getCurrentThreadCpuTime() - cpu;
        allocated = bean.getThreadAllocatedBytes(threadId) - allocated;
        for (int i = 0; i < collectors.size(); i++) {
            GarbageCollectorMXBean gc = collectors.get(i);
            gcCounts[i] = gc.getCollectionCount() - gcCounts[i];
            gcTimes[i] = gc.getCollectionTime() - gcTimes[i];
        }
        Arrays.sort(latencies);
        System.out.printf(Locale.ROOT, "%s requests=%d cpu_ms=%.4f bytes_per_request=%.0f p50_ms=%.4f p99_ms=%.4f%n",
                scenario, requests, cpu / (requests * 1e6), (double) allocated / requests,
                latencies[(requests - 1) / 2] / 1e6, latencies[(int) Math.ceil(requests * .99) - 1] / 1e6);
        for (int i = 0; i < collectors.size(); i++) {
            System.out.printf(Locale.ROOT, "gc=%s count=%d collector_ms=%d%n",
                    collectors.get(i).getName(), gcCounts[i], gcTimes[i]);
        }
    }

    private static <K, V> Map<K, V> mapOf2(K k1, V v1, K k2, V v2) {
        Map<K, V> map = new LinkedHashMap<K, V>(4);
        map.put(k1, v1);
        map.put(k2, v2);
        return Collections.unmodifiableMap(map);
    }

    private static <K, V> Map<K, V> mapOf4(K k1, V v1, K k2, V v2, K k3, V v3, K k4, V v4) {
        Map<K, V> map = new LinkedHashMap<K, V>(8);
        map.put(k1, v1);
        map.put(k2, v2);
        map.put(k3, v3);
        map.put(k4, v4);
        return Collections.unmodifiableMap(map);
    }
}
