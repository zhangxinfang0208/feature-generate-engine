package com.example.featuredag.performance;

import com.sun.management.ThreadMXBean;
import java.io.File;
import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;

/** Alternating independent class loaders. Only generate() is in the timed region. */
public final class ZipFanoutBenchmark {
    private static final ThreadMXBean MX = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
    private static volatile Object sink;

    private static URLClassLoader loader(String classes) throws Exception {
        List<URL> paths = new ArrayList<URL>();
        paths.add(new File(classes).toURI().toURL());
        for (String p : System.getProperty("java.class.path").split(File.pathSeparator)) {
            paths.add(new File(p).toURI().toURL());
        }
        return new URLClassLoader(paths.toArray(new URL[0]), ZipFanoutBenchmark.class.getClassLoader().getParent());
    }

    private static Supplier<?> load(ClassLoader loader, String[] row) throws Exception {
        Class<?> type = loader.loadClass("com.example.featuredag.performance.ZipFanoutWorkload");
        return (Supplier<?>) type.getConstructor(int.class, int.class, int.class, boolean.class, boolean.class)
                .newInstance(Integer.parseInt(row[1]), Integer.parseInt(row[2]), Integer.parseInt(row[3]),
                        Integer.parseInt(row[4]) == 1, Integer.parseInt(row[5]) == 1);
    }

    private static final class Samples {
        final int[] variant;
        final long[] start, wall, cpu, bytes;
        int position;

        Samples(int size) {
            variant = new int[size];
            start = new long[size];
            wall = new long[size];
            cpu = new long[size];
            bytes = new long[size];
        }

        void record(Supplier<?> task, int version, int count) {
            long tid = Thread.currentThread().getId();
            for (int i = 0; i < count; i++) {
                int j = position++;
                long b = MX.getThreadAllocatedBytes(tid);
                long c = MX.getCurrentThreadCpuTime();
                long before = System.nanoTime();
                sink = task.get();
                long after = System.nanoTime();
                cpu[j] = MX.getCurrentThreadCpuTime() - c;
                bytes[j] = MX.getThreadAllocatedBytes(tid) - b;
                variant[j] = version;
                start[j] = before;
                wall[j] = after - before;
            }
        }

        void write(PrintWriter out, String id, int block) {
            for (int j = 0; j < position; j++) {
                out.println(id + "," + variant[j] + "," + (j / (block * 2)) + "," + start[j]
                        + "," + wall[j] + "," + cpu[j] + "," + bytes[j]);
            }
            if (out.checkError()) throw new IllegalStateException("CSV write failed");
        }
    }

    private static void run(String[] row, ClassLoader base, ClassLoader patch, boolean reverse,
                            Random random, PrintWriter out) throws Exception {
        Supplier<?> first = load(reverse ? patch : base, row);
        Supplier<?> second = load(reverse ? base : patch, row);
        if (first.getClass() == second.getClass()) throw new AssertionError("Class loader isolation");
        Supplier<?>[] versions = reverse ? new Supplier<?>[]{second, first} : new Supplier<?>[]{first, second};
        int warm = Integer.parseInt(row[6]);
        int samples = Integer.parseInt(row[7]);
        int burst = Integer.parseInt(row[8]);
        int block = Integer.parseInt(row[9]);
        if (warm < 0 || samples <= 0 || burst <= 0 || block <= 0 || block % burst != 0
                || samples % block != 0) throw new IllegalArgumentException(row[0]);
        for (int i = 0; i < warm; i++) {
            sink = first.get();
            sink = second.get();
        }
        Samples buffer = new Samples(samples * 2);
        for (int i = 0; i < samples; i += burst) {
            int v = random.nextBoolean() ? 1 : 0;
            buffer.record(versions[v], v, burst);
            buffer.record(versions[1 - v], 1 - v, burst);
        }
        sink = null;
        buffer.write(out, row[0], block);
        System.out.println(row[0] + " n=" + samples + " end=" + System.nanoTime());
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5) throw new IllegalArgumentException("base patch matrix seed output");
        MX.setThreadCpuTimeEnabled(true);
        MX.setThreadAllocatedMemoryEnabled(true);
        int seed = Integer.parseInt(args[3]);
        Random random = new Random(seed);
        boolean reverse = (seed & 1) != 0;
        List<String> cases = Files.readAllLines(Paths.get(args[2]), StandardCharsets.UTF_8);
        cases.remove(0);
        if (reverse) Collections.reverse(cases);
        try (URLClassLoader base = loader(args[0]); URLClassLoader patch = loader(args[1]);
             PrintWriter out = new PrintWriter(args[4], "UTF-8")) {
            out.println("scenario,version,block,start_ns,wall_ns,cpu_ns,bytes");
            // Dedicated prelude for both versions even when the matrix order is reversed.
            Supplier<?> one = load(reverse ? patch : base, "warm,16,1,1,0,1".split(","));
            Supplier<?> two = load(reverse ? base : patch, "warm,16,1,1,0,1".split(","));
            for (int i = 0; i < Integer.getInteger("zip.prelude", 4000); i++) {
                sink = one.get();
                sink = two.get();
            }
            for (String line : cases) run(line.split(","), base, patch, reverse, random, out);
        }
    }
}
