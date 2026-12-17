package com.example.featuredag.performance;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineColumnarGenerateRequest;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.PhysicalNode;
import com.example.featuredag.runtime.RuntimeNodeState;
import com.example.featuredag.runtime.RuntimeTraceObserver;
import com.sun.management.ThreadMXBean;

import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 在线列式、两个独立筛选、1000 个共享历史元素。两版均开启融合。
 * 先核对执行分支、工作量和逐个输出，再在独立引擎上计时。使用方法见算子扩展文档。
 */
public final class ElementBindingBenchmark {
    private static final ThreadMXBean MX = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
    private static volatile Object sink;

    private enum Formula {
        BUCKET("discrete", "INT", "discrete(max(10,min(%s,900)),[10,100,500,900])"),
        TEXT("lower", "STRING", "lower(list_concat(%s,suffix))"),
        DELTA("to_bigint", "BIGINT", "to_bigint(calc_delta_seq(%s,1001,{\\\"divisor\\\":2,\\\"need_ceil\\\":1}))");

        final String root;
        final String type;
        final String expression;
        Formula(String root, String type, String expression) {
            this.root = root;
            this.type = type;
            this.expression = expression;
        }

        Object expected(int x) {
            switch (this) {
                case TEXT: return x + "#abc";
                case DELTA: return (1002L - x) / 2;
                case BUCKET: return x < 100 ? 1 : x < 500 ? 2 : x < 900 ? 3 : 4;
                default: throw new AssertionError(this);
            }
        }

        String output(String name, String indices) {
            return "{\"name\":\"" + name + "\",\"definition_type\":\"DERIVED\",\"type\":\"" + type
                    + "\",\"value_shape\":\"SEQUENCE\",\"expression\":\""
                    + String.format(expression, "slice_by_indices(xs," + indices + ")") + "\"}";
        }
    }

    private static String base(String name, String scope, String type) {
        return "{\"name\":\"" + name + "\",\"definition_type\":\"BASE\",\"type\":\"" + type
                + "\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"" + scope + "\"]},";
    }

    private static FeatureDagEngine engine(String config, RuntimeTraceObserver observer) {
        return FeatureDagEngine.init(config, InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .fusionEnabled(true).propagateMissingInputs(true).runtimeTraceObserver(observer).build());
    }

    private static final class Case {
        final String name;
        final OnlineColumnarGenerateRequest request;
        final FeatureDagEngine engine;

        Case(String name, Formula formula, int rows, int width, int range, boolean current) {
            this.name = name;
            String config = "{\"feature_set_name\":\"binding\",\"version\":\"1\",\"features\":["
                    + base("xs","USER","BIGINT") + base("suffix","USER","STRING")
                    + base("a","ITEM","INT") + base("b","ITEM","INT")
                    + formula.output("x","a") + "," + formula.output("y","b") + "]}";
            List<Long> xs = new ArrayList<Long>();
            for (long i = 1; i <= 1000; i++) xs.add(i);
            Map<String,List<?>> shared = new HashMap<String,List<?>>();
            shared.put("xs", xs);
            shared.put("suffix", Arrays.asList("AbC","ignored"));
            List<String> ids = new ArrayList<String>();
            Map<String,List<?>> columns = new HashMap<String,List<?>>();
            Map<String,List<?>> expected = new HashMap<String,List<?>>();
            Set<Integer> unique = new HashSet<Integer>();
            for (int col = 0; col < 2; col++) {
                List<List<Integer>> indices = new ArrayList<List<Integer>>();
                List<List<Object>> results = new ArrayList<List<Object>>();
                for (int row = 0; row < rows; row++) {
                    if (col == 0) ids.add("i" + row);
                    List<Integer> selection = new ArrayList<Integer>();
                    List<Object> output = new ArrayList<Object>();
                    for (int j = 0; j < width; j++) {
                        int position = (row * 10 + j + col * range / 2) % range;
                        selection.add(position);
                        unique.add(position);
                        output.add(formula.expected(position + 1));
                    }
                    indices.add(selection);
                    results.add(output);
                }
                columns.put(col == 0 ? "a" : "b", indices);
                expected.put(col == 0 ? "x" : "y", results);
            }
            request = new OnlineColumnarGenerateRequest("request", shared, ids, columns);
            boolean reuse = current || formula == Formula.DELTA;
            int[] counts = new int[3];
            FeatureDagEngine probe = engine(config, (id, plan, result) -> {
                for (PhysicalNode node : plan.nodes()) {
                    RuntimeNodeState state = result.nodeStates().get(node.physicalNodeId());
                    if ("sequence-element-wise".equals(node.executorConfig().get("rewriteRuleId"))) {
                        if (!reuse) throw new AssertionError("unexpected fusion");
                        counts[0]++;
                        counts[1] += state.dedupInputCount();
                        counts[2] += state.uniqueInputCount();
                    } else if (formula.root.equals(node.executorConfig().get("operatorName"))) {
                        if (reuse) throw new AssertionError("unfused root");
                        counts[0]++;
                        for (Object output : (List<?>) state.resultHandle().raw()) {
                            counts[1] += ((List<?>) output).size();
                        }
                        counts[2] = counts[1];
                    }
                }
            });
            engine = engine(config, RuntimeTraceObserver.NOOP);
            if (engine.describePhysicalPlan().contains("rewriteRuleId=sequence-element-wise") != reuse) {
                throw new AssertionError(name + " timed route");
            }
            for (FeatureDagEngine e : Arrays.asList(probe, engine)) {
                if (!expected.equals(e.generateColumnarResult(request).candidateFeatureColumns())) {
                    throw new AssertionError(name + " results");
                }
            }
            int visits = 2 * rows * width;
            int[] workload = {2, visits, reuse ? unique.size() : visits};
            if (!Arrays.equals(counts, workload)) throw new AssertionError(name + " " + Arrays.toString(counts));
            System.out.println(name + " nodes/visits/elements " + Arrays.toString(counts));
        }

        void run() { sink = engine.generateColumnarResult(request); }

        void measure(PrintWriter out, int n) {
            for (int i = 0; i < Math.max(50, n / 4); i++) run();
            long[] samples = new long[n * 3];
            long thread = Thread.currentThread().getId();
            for (int i = 0; i < n; i++) {
                long bytes = MX.getThreadAllocatedBytes(thread);
                long cpu = MX.getCurrentThreadCpuTime();
                long start = System.nanoTime();
                run();
                samples[3 * i] = System.nanoTime() - start;
                samples[3 * i + 1] = MX.getCurrentThreadCpuTime() - cpu;
                samples[3 * i + 2] = MX.getThreadAllocatedBytes(thread) - bytes;
            }
            for (int i = 0; i < n; i++) {
                out.println(name + "," + i + "," + samples[3 * i] + "," + samples[3 * i + 1] + "," + samples[3 * i + 2]);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4 || !Arrays.asList("before","after").contains(args[0])) {
            throw new IllegalArgumentException("before|after round samples output.csv");
        }
        boolean current = args[0].equals("after");
        int round = Integer.parseInt(args[1]);
        int samples = Integer.parseInt(args[2]);
        List<Case> jobs = Arrays.asList(
                new Case("bucket", Formula.BUCKET, 100, 50, 1000, current),
                new Case("text", Formula.TEXT, 100, 50, 1000, current),
                new Case("delta", Formula.DELTA, 100, 50, 1000, current),
                new Case("unique", Formula.BUCKET, 1, 500, 1000, current),
                new Case("empty", Formula.BUCKET, 100, 0, 1000, current),
                new Case("dense", Formula.BUCKET, 100, 200, 200, current));
        if (samples == 0) return;
        if (MX == null || !MX.isThreadCpuTimeEnabled() || !MX.isThreadAllocatedMemoryEnabled()) {
            throw new IllegalStateException("CPU and allocation counters required");
        }
        if (round % 2 == 0) Collections.reverse(jobs);
        long deadline = System.nanoTime() + 5_000_000_000L;
        do { for (Case job : jobs) job.run(); } while (System.nanoTime() < deadline);
        try (PrintWriter out = new PrintWriter(args[3], "UTF-8")) {
            out.println("case,iteration,wall_ns,cpu_ns,alloc_bytes");
            for (Case job : jobs) job.measure(out, samples);
            if (out.checkError()) throw new IllegalStateException("CSV write failed");
        }
    }
}
