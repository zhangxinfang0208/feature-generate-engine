package com.example.featuredag.performance;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.operator.BatchColumn;
import com.example.featuredag.operator.BatchDomain;
import com.example.featuredag.operator.BatchLayout;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.ListBatchColumn;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 500 候选、每行 5 个查询键。计时只包含算子批量执行，数据构造与逐行校验在计时外。 */
public final class SequenceReuseBenchmark {
    static final String CONFIG =
            "{\"feature_set_name\":\"sequence_reuse\",\"version\":\"1\",\"features\":[\n"
            + "  {\"name\":\"history\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"events\",\"definition_type\":\"BASE\",\"type\":\"EVENT_SEQUENCE\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},\n"
            + "  {\"name\":\"keys\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},\n"
            + "  {\"name\":\"indices\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\n"
            + "   \"expression\":\"find_indices_any(history,keys)\",\"output_policy\":\"OUTPUT\"},\n"
            + "  {\"name\":\"selected\",\"definition_type\":\"DERIVED\",\"type\":\"EVENT_SEQUENCE\",\"value_shape\":\"SEQUENCE\",\n"
            + "   \"expression\":\"hit(events,keys)\",\"output_policy\":\"OUTPUT\"},\n"
            + "  {\"name\":\"common\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\n"
            + "   \"expression\":\"intersection(history,keys)\",\"output_policy\":\"OUTPUT\"}]}\n";
    private static final int ROWS = 500;
    private static final OperatorRegistry REGISTRY = OperatorRegistry.standard();
    private static final ThreadMXBean MEMORY = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
    private static final OperatingSystemMXBean OS = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    private static final BatchLayout LAYOUT = new BatchLayout() {
        public int rowCount() { return ROWS; }
        public BatchDomain domain() { return BatchDomain.ONLINE_CANDIDATE; }
        public int groupIndexAt(int row) { return 0; }
        public int indexInGroupAt(int row) { return row; }
    };

    private static final class Task {
        private final String name;
        private final BatchOperatorCall call;

        Task(String name, BatchOperatorCall call) {
            this.name = name;
            this.call = call;
        }

        Task(String name, List<?> left, List<?> right) {
            this(name, new BatchOperatorCall(LAYOUT,
                    Arrays.<BatchColumn>asList(new ListBatchColumn(left), new ListBatchColumn(right))));
        }

        String name() {
            return name;
        }

        BatchOperatorCall call() {
            return call;
        }

        void verify() {
            BatchOperatorResult result = REGISTRY.evaluateBatch(name, call);
            for (int row = 0; row < ROWS; row++) {
                Object expected = REGISTRY.evaluate(name, Arrays.<Object>asList(
                        call.arguments().get(0).valueAt(row), call.arguments().get(1).valueAt(row)));
                if (!expected.equals(result.values().valueAt(row))) throw new AssertionError(name + " row " + row);
            }
        }
    }

    private static List<Task> tasks(int size, int reuse, int distinct) {
        List<List<String>> sources = new ArrayList<>();
        List<List<Map<String, Object>>> events = new ArrayList<>();
        List<List<String>> queries = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        List<Map<String, Object>> pool = new ArrayList<>();
        for (int i = 0; i < distinct; i++) {
            String key = Integer.toString(80000000 + i);
            keys.add(key);
            pool.add(mapOf2("key", (Object) key, "id", Integer.valueOf(i)));
        }
        for (int row = 0; row < ROWS; row++) {
            if (row % reuse == 0) {
                List<String> src = new ArrayList<>(size);
                List<Map<String, Object>> seq = new ArrayList<>(size);
                for (int i = 0; i < size; i++) {
                    int k = (row + i * 17) % distinct;
                    src.add(keys.get(k));
                    seq.add(pool.get(k));
                }
                sources.add(src);
                events.add(seq);
            } else {
                sources.add(sources.get(row - 1));
                events.add(events.get(row - 1));
            }
            List<String> targets = new ArrayList<>(5);
            for (int i = 0; i < 5; i++) targets.add(new String(keys.get((row * 13 + i * 29) % distinct)));
            queries.add(targets);
        }
        return Arrays.asList(new Task("find_indices_any", sources, queries), new Task("hit", events, queries),
                new Task("intersection", sources, queries), new Task("intersection", queries, sources));
    }

    private static Supplier<?> online(List<Task> tasks) {
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG,
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).build());
        Map<String, List<?>> shared = mapOf2(
                "history", (List<?>) tasks.get(0).call().arguments().get(0).valueAt(0),
                "events", (List<?>) tasks.get(1).call().arguments().get(0).valueAt(0));
        List<Map<String, List<?>>> candidates = new ArrayList<>();
        for (int row = 0; row < ROWS; row++) {
            candidates.add(Collections.<String, List<?>>singletonMap(
                    "keys", (List<?>) tasks.get(0).call().arguments().get(1).valueAt(row)));
        }
        OnlineGenerateRequest request = new OnlineGenerateRequest("bench", shared, candidates);
        List<Map<String, List<?>>> rows = engine.generate(request).candidateFeatureValues();
        String[] names = {"indices", "selected", "common"};
        for (int i = 0; i < names.length; i++) {
            Task task = tasks.get(i);
            BatchColumn expected = REGISTRY.evaluateBatch(task.name(), task.call()).values();
            for (int row = 0; row < ROWS; row++) {
                if (!expected.valueAt(row).equals(rows.get(row).get(names[i]))) {
                    throw new AssertionError(names[i] + " row " + row);
                }
            }
        }
        return () -> engine.generate(request);
    }

    private static final class Worker {
        private final long[] ns = new long[500_000];
        private int count;
        private long bytes;
        private volatile Object sink;

        void run(List<Task> tasks, Supplier<?> generate, long deadline) {
            long threadId = Thread.currentThread().getId();
            long startBytes = MEMORY.getThreadAllocatedBytes(threadId);
            count = 0;
            long now;
            do {
                long start = System.nanoTime();
                if (generate != null) sink = generate.get();
                else for (Task task : tasks) sink = REGISTRY.evaluateBatch(task.name(), task.call());
                now = System.nanoTime();
                ns[count++] = now - start;
            } while (now < deadline && count < ns.length);
            bytes = MEMORY.getThreadAllocatedBytes(threadId) - startBytes;
        }
    }

    private static void measure(List<Task> tasks, Supplier<?> generate, int threads, int warm, int seconds,
                                String label) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            Worker[] workers = new Worker[threads];
            Arrays.setAll(workers, i -> new Worker());
            for (int phase = 0; phase < 2; phase++) {
                CountDownLatch ready = new CountDownLatch(threads);
                CountDownLatch start = new CountDownLatch(1);
                long[] deadline = new long[1];
                List<Future<?>> futures = new ArrayList<>();
                for (Worker worker : workers) {
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        start.await();
                        worker.run(tasks, generate, deadline[0]);
                        return null;
                    }));
                }
                ready.await();
                long cpu = OS.getProcessCpuTime();
                deadline[0] = System.nanoTime() + (phase == 0 ? warm : seconds) * 1_000_000_000L;
                start.countDown();
                for (Future<?> future : futures) future.get();
                cpu = OS.getProcessCpuTime() - cpu;
                if (phase == 0) continue;
                long[] times = Arrays.stream(workers).flatMapToLong(w -> Arrays.stream(w.ns, 0, w.count)).sorted().toArray();
                double bytes = Arrays.stream(workers).mapToLong(w -> w.bytes).sum() / (double) times.length;
                System.out.printf(Locale.ROOT, "%s,%d,%d,%.4f,%.2f,%.4f,%.4f%n", label, threads, times.length,
                        cpu / 1e6 / times.length, bytes / 1024, times[(times.length - 1) / 2] / 1e6,
                        times[(int) Math.ceil(times.length * .99) - 1] / 1e6);
            }
        } finally {
            pool.shutdown();
            boolean terminated = false;
            try {
                terminated = pool.awaitTermination(1L, TimeUnit.MINUTES);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            if (!terminated) {
                pool.shutdownNow();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        int size = Integer.parseInt(args[0]), reuse = Integer.parseInt(args[1]), distinct = Integer.parseInt(args[2]);
        int threads = Integer.parseInt(args[3]), warm = Integer.parseInt(args[4]), seconds = Integer.parseInt(args[5]);
        List<Task> tasks = tasks(size, reuse, distinct);
        for (Task task : tasks) task.verify();
        String label = size + "," + reuse + "," + distinct + ",";
        if (args.length == 7 && args[6].equals("generate")) {
            if (reuse != ROWS) throw new IllegalArgumentException("generate requires one shared history");
            measure(tasks, online(tasks), threads, warm, seconds, label + "generate");
        } else if (threads == 1) {
            for (int i = 0; i < tasks.size(); i++) {
                String name = i == 3 ? "intersection_right" : tasks.get(i).name();
                measure(Collections.singletonList(tasks.get(i)), null, 1, warm, seconds, label + name);
            }
        } else {
            measure(tasks.subList(0, 3), null, threads, warm, seconds, label + "combined");
        }
    }

    private static <K, V> Map<K, V> mapOf2(K k1, V v1, K k2, V v2) {
        Map<K, V> map = new LinkedHashMap<K, V>(4);
        map.put(k1, v1);
        map.put(k2, v2);
        return Collections.unmodifiableMap(map);
    }
}
