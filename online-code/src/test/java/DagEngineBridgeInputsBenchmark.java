import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineColumnarGenerateResult;
import com.example.featuredag.config.FeatureConfigLoader;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.sun.management.ThreadMXBean;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

/** Standalone benchmark of the actual bridge. Raw input construction and correctness checks are untimed. */
public final class DagEngineBridgeInputsBenchmark {
    private static final int BASES = 320;
    private static final int OUTPUTS = 320;
    private static final int HISTORY = 365;
    private static final int CANDIDATES = 300;
    private static final int POOL_SIZE = 4;
    private static final int DEFAULT = -999;
    private static final boolean STRING_MATCH = "STRING".equals(System.getProperty("bridge.matchKeyType", "INT"));
    private static volatile Object sink;

    private enum Scenario { CLEAN, MISSING50 }
    private enum Mode {
        ROW_BRIDGE, COLUMN_BRIDGE, NATIVE_COLUMN_BRIDGE,
        ROW_END_TO_END, COLUMN_END_TO_END, COLUMN_RESULT_END_TO_END, NATIVE_COLUMN_RESULT_END_TO_END
    }
    private record Fixture(String id, Map<String, Object> shared,
            Map<String, Map<String, Object>> items, Map<String, List<?>> columns,
            List<String> ids, List<Map<String, List<?>>> expected) {}

    // 原有 INT 模型保留为对照。仅把 40 条计数链使用的共享序列和对应的 20 个 ITEM 键改为 STRING。
    private static boolean stringSource(int i) {
        return STRING_MATCH && i % 4 == 0 && (i < 160 || i >= 240);
    }

    private static String numericSource(int i) {
        return stringSource(i) ? "to_int(b" + i + ")" : "b" + i;
    }

    private static String config() {
        StringJoiner features = new StringJoiner(",");
        for (int i = 0; i < BASES; i++) {
            features.add("""
                    {"name":"b%d","definition_type":"BASE","type":"%s","value_shape":"%s",
                     "entity_scopes":["%s"],"dft":%s}
                    """.formatted(i, stringSource(i) ? "STRING" : "INT", i < 160 ? "SEQUENCE" : "SCALAR",
                    i < 200 ? "USER" : i < 240 ? "SCENE" : "ITEM", stringSource(i) ? "\"-1\"" : "-1"));
        }
        for (int i = 0; i < OUTPUTS; i++) {
            String item = "b" + (240 + i % 80);
            String expr;
            if (i < 160) {
                String selection = "find_indices(b" + i + "," + item + ")";
                expr = switch (i % 4) {
                    case 0 -> "get_seq_length(" + selection + ")";
                    case 1 -> "count_distinct(slice_by_indices(b" + i + "," + selection + "))";
                    case 2 -> "add(count_distinct(b" + i + ")," + item + ")";
                    default -> "slice_by_indices(b" + i + "," + selection + ")";
                };
            } else {
                expr = "add(mul(" + numericSource(i) + ",2)," + numericSource(240 + i % 80) + ")";
            }
            features.add("""
                    {"name":"d%d","definition_type":"DERIVED","type":"INT","value_shape":"%s",
                     "expression":"%s","dft":%d,"output_policy":"OUTPUT"}
                    """.formatted(i, sequenceOutput(i) ? "SEQUENCE" : "SCALAR", expr, DEFAULT));
        }
        return "{\"feature_set_name\":\"input_bridge_benchmark\",\"version\":\"1\",\"features\":[" + features + "]}";
    }

    private static boolean sequenceOutput(int feature) {
        return feature < 160 && feature % 4 == 3;
    }

    private static int itemValue(int feature, int row, int seed) {
        return 1 + (row * 13 + feature * 3 + seed * 5) % 80;
    }

    private static int sharedScalar(int feature, int seed) {
        return 1 + (feature + seed * 7) % 64;
    }

    private static int sequenceValue(int feature, int index, int seed) {
        return 1 + (index * 17 + feature * 7 + seed * 11) % 64;
    }

    private static Fixture fixture(Scenario scenario, int seed) {
        Map<String, Object> shared = new LinkedHashMap<>();
        for (int i = 0; i < 240; i++) {
            if (i < 160) {
                List<Object> sequence = new ArrayList<>(HISTORY);
                for (int j = 0; j < HISTORY; j++) {
                    int value = sequenceValue(i, j, seed);
                    sequence.add(stringSource(i) ? Integer.toString(value) : value);
                }
                shared.put("raw_b" + i, sequence);
            } else {
                shared.put("raw_b" + i, List.of(Integer.toString(sharedScalar(i, seed))));
            }
        }
        Map<String, Map<String, Object>> items = new HashMap<>();
        List<String> ids = new ArrayList<>();
        List<Map<String, List<?>>> expected = new ArrayList<>();
        for (int row = 0; row < CANDIDATES; row++) {
            String id = "item-" + seed + "-" + row;
            ids.add(id);
            boolean missing = scenario == Scenario.MISSING50 && (row + seed) % 2 == 0;
            Map<String, Object> values = new LinkedHashMap<>();
            if (!missing) {
                for (int i = 240; i < BASES; i++) {
                    // 业务字段使用单元素字符串 List，桥接真实执行字符串到 INT 的转换。
                    values.put("raw_b" + i, List.of(Integer.toString(itemValue(i, row, seed))));
                }
            }
            items.put(id, values);
            expected.add(expectedRow(row, seed, missing));
        }
        // 上游已经按列提供原始字符串。数据准备在计时之外，字符串到 INT 的转换仍由桥接执行。
        Map<String, List<?>> columns = new HashMap<>();
        for (int i = 240; i < BASES; i++) {
            String field = "raw_b" + i;
            List<Object> column = new ArrayList<>(CANDIDATES);
            for (String id : ids) {
                List<?> raw = (List<?>) items.get(id).get(field);
                column.add(raw == null ? null : raw.getFirst());
            }
            columns.put(field, column);
        }
        return new Fixture("pool-" + seed, shared, items, columns, ids, expected);
    }

    /** Independent formula oracle; never calls a DAG operator or reuses bridge-normalized values. */
    private static Map<String, List<?>> expectedRow(int row, int seed, boolean missing) {
        Map<String, List<?>> expected = new LinkedHashMap<>();
        for (int i = 0; i < OUTPUTS; i++) {
            List<?> value;
            if (missing) {
                value = List.of(DEFAULT);
            } else {
                int item = itemValue(240 + i % 80, row, seed);
                if (i < 160) {
                    List<Integer> matches = new ArrayList<>();
                    for (int j = 0; j < HISTORY; j++) {
                        int v = sequenceValue(i, j, seed);
                        if (v == item) matches.add(v);
                    }
                    value = switch (i % 4) {
                        case 0 -> List.of(matches.size());
                        case 1 -> List.of(matches.isEmpty() ? 0 : 1);
                        case 2 -> List.of(64L + item);
                        default -> matches;
                    };
                } else {
                    int input = i < 240 ? sharedScalar(i, seed) : itemValue(i, row, seed);
                    value = List.of((long) input * 2 + item);
                }
            }
            expected.put("d" + i, value);
        }
        return expected;
    }

    private static void verifyRows(Fixture fixture, GenerateResult result) {
        if (!result.featureValues().isEmpty() || !fixture.expected.equals(result.candidateFeatureValues())) {
            throw new AssertionError("row outputs differ from independent oracle: " + fixture.id);
        }
    }

    private static void verifyColumns(Fixture fixture, OnlineColumnarGenerateResult result) {
        if (!fixture.ids.equals(result.candidateIds()) || !result.sharedFeatureValues().isEmpty()
                || result.candidateFeatureColumns().size() != OUTPUTS) {
            throw new AssertionError("column layout: " + fixture.id);
        }
        for (int i = 0; i < OUTPUTS; i++) {
            List<?> column = result.candidateFeatureColumns().get("d" + i);
            if (column.size() != CANDIDATES) throw new AssertionError("candidate count");
            for (int row = 0; row < CANDIDATES; row++) {
                List<?> expected = fixture.expected.get(row).get("d" + i);
                Object cell = sequenceOutput(i) ? expected : expected.getFirst();
                if (!cell.equals(column.get(row))) {
                    throw new AssertionError("column d" + i + " row " + row + ": " + cell + " != " + column.get(row));
                }
            }
        }
    }

    private static void verify(FeatureDagEngine engine, DagEngineBridgeInputs bridge, List<Fixture> fixtures) {
        if (engine.requiredInputNames().size() != BASES || engine.requiredCandidateInputNames().size() != 80) {
            throw new AssertionError("unreachable model inputs");
        }
        for (Fixture fixture : fixtures) {
            var rows = bridge.toOnlineRequest(fixture.id, fixture.shared, fixture.items, fixture.ids);
            var columns = bridge.toOnlineColumnarRequest(fixture.id, fixture.shared, fixture.items, fixture.ids);
            verifyRows(fixture, engine.generate(rows));
            verifyRows(fixture, engine.generateColumnar(columns));
            verifyColumns(fixture, engine.generateColumnarResult(columns));
            var nativeColumns = bridge.fromColumns(fixture.id, fixture.shared, fixture.columns, fixture.ids);
            verifyColumns(fixture, engine.generateColumnarResult(nativeColumns));
        }
    }

    private static Runnable invocation(Mode mode, FeatureDagEngine engine, DagEngineBridgeInputs bridge, Fixture f) {
        return switch (mode) {
            case ROW_BRIDGE -> () -> sink = bridge.toOnlineRequest(f.id, f.shared, f.items, f.ids);
            case COLUMN_BRIDGE -> () -> sink = bridge.toOnlineColumnarRequest(f.id, f.shared, f.items, f.ids);
            case NATIVE_COLUMN_BRIDGE -> () -> sink = bridge.fromColumns(f.id, f.shared, f.columns, f.ids);
            case ROW_END_TO_END -> () -> sink = engine.generate(bridge.toOnlineRequest(f.id, f.shared, f.items, f.ids));
            case COLUMN_END_TO_END -> () -> sink = engine.generateColumnar(
                    bridge.toOnlineColumnarRequest(f.id, f.shared, f.items, f.ids));
            case COLUMN_RESULT_END_TO_END -> () -> sink = engine.generateColumnarResult(
                    bridge.toOnlineColumnarRequest(f.id, f.shared, f.items, f.ids));
            case NATIVE_COLUMN_RESULT_END_TO_END -> () -> sink = engine.generateColumnarResult(
                    bridge.fromColumns(f.id, f.shared, f.columns, f.ids));
        };
    }

    public static void main(String[] args) {
        if (args.length != 5) throw new IllegalArgumentException("mode scenario warmupSeconds requests round");
        Mode mode = Mode.valueOf(args[0]);
        Scenario scenario = Scenario.valueOf(args[1]);
        int warmupSeconds = Integer.parseInt(args[2]);
        int requests = Integer.parseInt(args[3]);
        int round = Integer.parseInt(args[4]);
        if (warmupSeconds < 0 || requests < 1 || round < 1) throw new IllegalArgumentException("invalid run length");
        String config = config();
        boolean fusion = Boolean.getBoolean("bridge.fusionEnabled");
        var engine = FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .fusionEnabled(fusion).propagateMissingInputs(true).build());
        long matches = engine.describePhysicalPlan().lines().filter(line -> line.contains("matchMode=FREQUENCY")).count();
        if (matches != (fusion && STRING_MATCH ? 40 : 0)) {
            throw new AssertionError("Unexpected frequency fusion count: " + matches);
        }
        Map<String, String> fields = new HashMap<>();
        for (int i = 0; i < BASES; i++) fields.put("b" + i, "raw_b" + i);
        var bridge = new DagEngineBridgeInputs(FeatureConfigLoader.load(config), engine, fields, "^");
        List<Fixture> fixtures = new ArrayList<>();
        for (int seed = 0; seed < POOL_SIZE; seed++) fixtures.add(fixture(scenario, seed));
        verify(engine, bridge, fixtures);
        Runnable[] calls = new Runnable[POOL_SIZE];
        for (int i = 0; i < calls.length; i++) calls[i] = invocation(mode, engine, bridge, fixtures.get(i));
        long deadline = System.nanoTime() + warmupSeconds * 1_000_000_000L;
        for (int i = 0; System.nanoTime() < deadline; i++) calls[i & (POOL_SIZE - 1)].run();

        ThreadMXBean thread = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        thread.setThreadCpuTimeEnabled(true);
        thread.setThreadAllocatedMemoryEnabled(true);
        var os = ManagementFactory.getPlatformMXBean(com.sun.management.OperatingSystemMXBean.class);
        List<GarbageCollectorMXBean> collectors = ManagementFactory.getGarbageCollectorMXBeans();
        long[] counts = collectors.stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).toArray();
        long[] gcTimes = collectors.stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).toArray();
        long[] durations = new long[requests];
        long allocated = thread.getCurrentThreadAllocatedBytes();
        long cpu = thread.getCurrentThreadCpuTime();
        long processCpu = os.getProcessCpuTime();
        long begin = System.nanoTime();
        for (int i = 0; i < requests; i++) {
            long start = System.nanoTime();
            calls[i & (POOL_SIZE - 1)].run();
            durations[i] = System.nanoTime() - start;
        }
        long elapsed = System.nanoTime() - begin;
        processCpu = os.getProcessCpuTime() - processCpu;
        cpu = thread.getCurrentThreadCpuTime() - cpu;
        allocated = thread.getCurrentThreadAllocatedBytes() - allocated;
        Arrays.sort(durations);
        long cycles = 0, gcMs = 0;
        for (int i = 0; i < collectors.size(); i++) {
            long count = collectors.get(i).getCollectionCount() - counts[i];
            long time = collectors.get(i).getCollectionTime() - gcTimes[i];
            if (collectors.get(i).getName().contains("Cycles")) { cycles += count; gcMs += time; }
        }
        System.out.printf(Locale.ROOT, "%d,%s,%s,%d,%d,%.6f,%.6f,%.1f,%.6f,%.6f,%.3f,%d,%d%n",
                round, scenario, mode, warmupSeconds, requests, cpu / (requests * 1e6), processCpu / (requests * 1e6),
                (double) allocated / requests, durations[(int) Math.ceil(requests * .50) - 1] / 1e6,
                durations[(int) Math.ceil(requests * .99) - 1] / 1e6, elapsed / 1e9, cycles, gcMs);
    }
}
