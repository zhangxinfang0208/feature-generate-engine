package com.example.featuredag.runtime;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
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
    private static final Pool SHARED = new Pool(Math.max(1, Runtime.getRuntime().availableProcessors() - 1));

    /** 每个已提交的任务都占用一个全局名额，含正在交接给空闲线程的任务。 */
    static final class Pool implements AutoCloseable {
        private final int limit;
        private final Semaphore free;
        private final ThreadPoolExecutor executor;

        Pool(int capacity) {
            ThreadFactory factory = isolatedFactory();
            limit = factory == null ? 0 : capacity;
            free = new Semaphore(limit);
            if (limit == 0) {
                executor = null;
                return;
            }
            // 上一层刚归还名额时，线程可能还没进入 take/poll。缓冲区只容纳已获名额的交接，
            // 不额外接纳等待名额的任务，也不依赖拒绝异常来判断饱和。
            executor = new ThreadPoolExecutor(limit, limit, 30L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<Runnable>(limit), factory);
            executor.allowCoreThreadTimeOut(true);
        }

        @Override public void close() {
            if (executor != null) executor.shutdown();
        }
    }

    // 只查找公开构造器，保持 Java 8 编译兼容。运行时无法关闭继承时仅用调用线程。
    private static ThreadFactory isolatedFactory() {
        final Constructor<Thread> constructor;
        try {
            constructor = Thread.class.getConstructor(ThreadGroup.class, Runnable.class,
                    String.class, long.class, boolean.class);
        } catch (NoSuchMethodException | SecurityException unavailable) {
            return null;
        }
        return task -> {
            try {
                Thread thread = constructor.newInstance(null, task,
                        "feature-dag-node-" + IDS.incrementAndGet(), 0L, false);
                thread.setContextClassLoader(NodeWorkers.class.getClassLoader());
                thread.setDaemon(true);
                return thread;
            } catch (InvocationTargetException failure) {
                Throwable cause = failure.getCause();
                if (cause instanceof Error) throw (Error) cause;
                throw new IllegalStateException("Cannot create isolated node worker", cause);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Cannot create isolated node worker", failure);
            }
        };
    }

    private final Pool pool;
    private final int helpers;
    private final Semaphore available;

    NodeWorkers(int parallelism) {
        this(parallelism, SHARED);
    }

    NodeWorkers(int parallelism, Pool pool) {
        this.pool = pool;
        helpers = Math.min(pool.limit, parallelism - 1);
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
        ThreadPoolExecutor executor = pool.executor;
        if (nodes.size() <= 1 || executor == null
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
                    executor.execute(assist);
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
