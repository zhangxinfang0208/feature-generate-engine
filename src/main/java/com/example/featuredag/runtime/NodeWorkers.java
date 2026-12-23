package com.example.featuredag.runtime;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/** 调用线程参与计算。不等待辅助线程名额，繁忙时由当前线程继续领取工作。 */
final class NodeWorkers {
    private static final AtomicInteger IDS = new AtomicInteger();

    private static final class Shared {
        private static final Pool POOL = new Pool(Math.max(1, Runtime.getRuntime().availableProcessors() - 1), 0);
    }

    /** 每个已提交的任务都占用一个全局名额，含正在交接给空闲线程的任务。 */
    static final class Pool implements AutoCloseable {
        private final int limit;
        private final Semaphore free = new Semaphore(0);
        private final ThreadPoolExecutor executor;

        Pool(int capacity) {
            this(capacity, capacity);
        }

        Pool(int capacity, int initialSize) {
            limit = capacity;
            ThreadFactory factory = task -> {
                Thread thread = new Thread(task, "feature-dag-node-" + IDS.incrementAndGet());
                thread.setContextClassLoader(NodeWorkers.class.getClassLoader());
                thread.setDaemon(true);
                return thread;
            };
            // 上一层刚归还名额时，线程可能还没进入 take/poll。缓冲区只容纳已获名额的交接，
            // 不额外接纳等待名额的任务，也不依赖拒绝异常来判断饱和。
            executor = new ThreadPoolExecutor(0, limit, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<Runnable>(limit), factory);
            ensureWorkers(initialSize);
        }

        // 初始化或扩容时在引擎初始化线程上预启动。只按最大已绑定并行需求扩容。
        private synchronized void ensureWorkers(int size) {
            int previous = executor.getCorePoolSize();
            if (size <= previous) return;
            try {
                executor.setCorePoolSize(size);
                executor.prestartAllCoreThreads();
            } catch (RuntimeException | Error failure) {
                executor.setCorePoolSize(previous);
                throw failure;
            }
            free.release(size - previous);
        }

        // 避免 execute 在 setCorePoolSize 与预启动之间从请求线程创建新线程。
        private synchronized void submit(Runnable task) {
            executor.execute(task);
        }

        @Override public void close() {
            executor.shutdown();
        }
    }

    private final Pool pool;
    private final int helpers;
    private final Semaphore available;

    NodeWorkers(int parallelism) {
        this(parallelism, Shared.POOL);
    }

    NodeWorkers(int parallelism, Pool pool) {
        this.pool = pool;
        helpers = Math.min(pool.limit, parallelism - 1);
        pool.ensureWorkers(helpers);
        available = new Semaphore(helpers);
    }

    private boolean tryAcquire() {
        if (!available.tryAcquire()) return false;
        if (pool.free.tryAcquire()) return true;
        available.release();
        return false;
    }

    private void release() {
        pool.free.release();
        available.release();
    }

    void execute(List<Integer> nodes, IntConsumer executeNode) {
        checkInterrupted();
        if (nodes.size() <= 1
                || available.availablePermits() == 0 || pool.free.availablePermits() == 0) {
            for (int i = 0; i < nodes.size(); i++) {
                executeNode.accept(nodes.get(i));
                checkInterrupted();
            }
            return;
        }
        int count = Math.min(helpers, nodes.size() - 1);
        Work work = new Work(nodes, executeNode);
        CountDownLatch finished = new CountDownLatch(count);
        Runnable assist = () -> {
            try {
                work.run();
            } finally {
                release();
                finished.countDown();
            }
        };
        int submitted = 0;
        try {
            while (submitted < count && !work.stop && !work.caller.isInterrupted() && tryAcquire()) {
                try {
                    pool.submit(assist);
                    submitted++;
                } catch (RuntimeException | Error failure) {
                    release();
                    work.stop = true;
                    throw failure;
                }
            }
            work.run();
        } finally {
            for (int i = submitted; i < count; i++) finished.countDown();
            // 取消不能只取消 Future。发布 trace 或归还借用输入前必须等已开始的节点退出。
            boolean interrupted = false;
            while (true) {
                try {
                    finished.await();
                    break;
                } catch (InterruptedException cancelled) {
                    interrupted = true;
                    work.stop = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
        if (work.failure instanceof Error) throw (Error) work.failure;
        if (work.failure != null) throw (RuntimeException) work.failure;
        checkInterrupted();
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Physical node execution interrupted");
        }
    }

    private static final class Work {
        private final List<Integer> nodes;
        private final IntConsumer executeNode;
        private final Thread caller = Thread.currentThread();
        private final AtomicInteger next = new AtomicInteger();
        private volatile boolean stop;
        private int failedIndex = Integer.MAX_VALUE;
        private Throwable failure;

        Work(List<Integer> nodes, IntConsumer executeNode) {
            this.nodes = nodes;
            this.executeNode = executeNode;
        }

        void run() {
            while (!stop && !caller.isInterrupted()) {
                int offset = next.getAndIncrement();
                if (offset >= nodes.size()) return;
                int index = nodes.get(offset);
                try {
                    executeNode.accept(index);
                } catch (RuntimeException | Error error) {
                    failed(index, error);
                    return;
                }
            }
        }

        private synchronized void failed(int index, Throwable error) {
            stop = true;
            // 多个在途节点失败时，按计划顺序选择根因，致命 Error 优先。
            if (failure == null || (error instanceof Error && !(failure instanceof Error))
                    || ((error instanceof Error) == (failure instanceof Error) && index < failedIndex)) {
                failure = error;
                failedIndex = index;
            }
        }
    }
}
