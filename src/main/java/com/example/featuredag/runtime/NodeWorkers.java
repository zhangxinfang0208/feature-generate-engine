package com.example.featuredag.runtime;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/** 调用线程参与计算。辅助线程无排队、无嵌套等待，繁忙时由当前线程继续领取工作。 */
final class NodeWorkers {
    private static final int LIMIT = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
    private static final AtomicInteger IDS = new AtomicInteger();
    private static final ThreadPoolExecutor POOL = new ThreadPoolExecutor(
            0, LIMIT, 30L, TimeUnit.SECONDS, new SynchronousQueue<Runnable>(), task -> {
                Thread thread = new Thread(task, "feature-dag-node-" + IDS.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            });

    private final int helpers;
    private final Semaphore available;

    NodeWorkers(int parallelism) {
        helpers = Math.min(LIMIT, parallelism - 1);
        available = new Semaphore(helpers);
    }

    void execute(List<Integer> nodes, IntConsumer executeNode) {
        checkInterrupted();
        if (nodes.size() == 1) {
            executeNode.accept(nodes.get(0));
            checkInterrupted();
            return;
        }
        int count = Math.min(helpers, nodes.size() - 1);
        Work work = new Work(nodes, executeNode);
        CountDownLatch finished = new CountDownLatch(count);
        Runnable assist = () -> {
            try {
                work.run();
            } finally {
                available.release();
                finished.countDown();
            }
        };
        int submitted = 0;
        try {
            while (submitted < count && available.tryAcquire()) {
                try {
                    POOL.execute(assist);
                    submitted++;
                } catch (RejectedExecutionException busy) {
                    available.release();
                    break;
                } catch (RuntimeException | Error failure) {
                    available.release();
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
