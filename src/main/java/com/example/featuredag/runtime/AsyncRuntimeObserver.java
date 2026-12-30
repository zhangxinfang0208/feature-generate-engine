package com.example.featuredag.runtime;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 将请求线程上的观测回调转换为非阻塞入队，并由单个守护线程批量导出。
 * 队列满或观察器关闭后只增加 dropped，不阻塞也不影响 DAG 执行。
 */
public final class AsyncRuntimeObserver implements RuntimeObserver, AutoCloseable {
    private static final Duration DEFAULT_CLOSE_TIMEOUT = Duration.ofSeconds(5);
    private static final AtomicLong THREAD_SEQUENCE = new AtomicLong();

    private final ArrayBlockingQueue<ExecutionDiagnostics> queue;
    private final int batchSize;
    private final long pollIntervalNanos;
    private final Consumer<List<ExecutionDiagnostics>> sink;
    // 短临界区仅协调 closed、非阻塞 offer+accepted/dropped 与统计快照，绝不在锁内调用 sink 或等待。
    private final Object stateLock = new Object();
    private volatile boolean closed;
    private long accepted;
    private long dropped;
    private long exported;
    private long exportFailures;
    private final Object drainMonitor = new Object();
    private final Thread worker;

    public AsyncRuntimeObserver(
            int queueCapacity,
            int batchSize,
            Duration pollInterval,
            Consumer<List<ExecutionDiagnostics>> sink) {
        if (queueCapacity <= 0) {
            throw new IllegalArgumentException("queueCapacity must be positive");
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        this.queue = new ArrayBlockingQueue<ExecutionDiagnostics>(queueCapacity);
        this.batchSize = batchSize;
        this.pollIntervalNanos = requirePositiveNanos(pollInterval, "pollInterval");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.worker = new Thread(
                this::runWorker,
                "feature-dag-observer-" + THREAD_SEQUENCE.incrementAndGet());
        this.worker.setDaemon(true);
        this.worker.start();
    }

    @Override
    public void onExecutionCompleted(ExecutionDiagnostics diagnostics) {
        Objects.requireNonNull(diagnostics, "diagnostics");
        synchronized (stateLock) {
            if (closed || !queue.offer(diagnostics)) {
                dropped++;
                return;
            }
            accepted++;
        }
    }

    public AsyncObserverStats stats() {
        long acceptedSnapshot;
        long droppedSnapshot;
        long exportedSnapshot;
        long exportFailuresSnapshot;
        synchronized (stateLock) {
            acceptedSnapshot = accepted;
            droppedSnapshot = dropped;
            exportedSnapshot = exported;
            exportFailuresSnapshot = exportFailures;
        }
        long pending = acceptedSnapshot - exportedSnapshot - exportFailuresSnapshot;
        return new AsyncObserverStats(
                acceptedSnapshot,
                droppedSnapshot,
                exportedSnapshot,
                exportFailuresSnapshot,
                pending > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) pending);
    }

    /** 等待已接受的数据导出完成；不会接管或关闭观察器。 */
    public boolean awaitDrained(Duration timeout) {
        long timeoutNanos = requireNonNegativeNanos(timeout, "timeout");
        long deadline = saturatedAdd(System.nanoTime(), timeoutNanos);
        long target = acceptedCount();
        synchronized (drainMonitor) {
            while (completedCount() < target) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return false;
                try {
                    TimeUnit.NANOSECONDS.timedWait(drainMonitor, remaining);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    @Override
    public void close() {
        close(DEFAULT_CLOSE_TIMEOUT);
    }

    /** 停止接收新数据并在超时范围内尽量排空队列。 */
    public boolean close(Duration timeout) {
        long timeoutNanos = requireNonNegativeNanos(timeout, "timeout");
        synchronized (stateLock) {
            closed = true;
        }
        worker.interrupt();
        long deadline = saturatedAdd(System.nanoTime(), timeoutNanos);
        while (worker.isAlive()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return false;
            try {
                TimeUnit.NANOSECONDS.timedJoin(worker, remaining);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    private void runWorker() {
        List<ExecutionDiagnostics> batch = new ArrayList<ExecutionDiagnostics>(batchSize);
        try {
            while (true) {
                ExecutionDiagnostics first;
                if (closed) {
                    // closed 后不再有新入队，清除 close 中断并直接非阻塞 poll 排空，避免整次空等。
                    Thread.interrupted();
                    first = queue.poll();
                    if (first == null) break;
                } else {
                    try {
                        first = queue.poll(pollIntervalNanos, TimeUnit.NANOSECONDS);
                    } catch (InterruptedException ignored) {
                        // close 通过中断唤醒空闲 worker；下一轮按 closed 状态非阻塞排空。
                        continue;
                    }
                    if (first == null) continue;
                }
                batch.add(first);
                while (batch.size() < batchSize) {
                    ExecutionDiagnostics next = queue.poll();
                    if (next == null) break;
                    batch.add(next);
                }
                if (closed) {
                    Thread.interrupted();
                }
                export(batch);
            }
        } finally {
            // 无论正常退出还是异常终止，都要唤醒等待排空的调用方
            signalDrainWaiters();
        }
    }

    private void export(List<ExecutionDiagnostics> batch) {
        int size = batch.size();
        boolean succeeded = false;
        try {
            sink.accept(Collections.unmodifiableList(new ArrayList<ExecutionDiagnostics>(batch)));
            succeeded = true;
        } catch (Throwable ignored) {
            // 含 Error：sink 的 NoClassDefFoundError/OOM 等不得杀死唯一 worker 线程，
            // 否则队列满后所有数据静默丢弃且 awaitDrained 空等
        } finally {
            batch.clear();
            synchronized (stateLock) {
                if (succeeded) {
                    exported += size;
                } else {
                    exportFailures += size;
                }
            }
            signalDrainWaiters();
        }
    }

    private long acceptedCount() {
        synchronized (stateLock) {
            return accepted;
        }
    }

    private long completedCount() {
        synchronized (stateLock) {
            return exported + exportFailures;
        }
    }

    private void signalDrainWaiters() {
        synchronized (drainMonitor) {
            drainMonitor.notifyAll();
        }
    }

    private static long requirePositiveNanos(Duration value, String field) {
        long nanos = requireNonNegativeNanos(value, field);
        if (nanos == 0) throw new IllegalArgumentException(field + " must be positive");
        return nanos;
    }

    private static long requireNonNegativeNanos(Duration value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isNegative()) throw new IllegalArgumentException(field + " must not be negative");
        try {
            return value.toNanos();
        } catch (ArithmeticException error) {
            throw new IllegalArgumentException(field + " is too large", error);
        }
    }

    private static long saturatedAdd(long left, long right) {
        long result = left + right;
        if (((left ^ result) & (right ^ result)) < 0) return Long.MAX_VALUE;
        return result;
    }
}
