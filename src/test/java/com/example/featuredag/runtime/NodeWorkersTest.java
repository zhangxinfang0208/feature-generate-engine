package com.example.featuredag.runtime;

import org.junit.After;
import org.junit.Test;

import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class NodeWorkersTest {
    private final NodeWorkers.Pool pool = new NodeWorkers.Pool(1);

    @After public void closePool() {
        pool.close();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue("worker did not reach barrier", latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test public void bindingPrestartsOnlyRequiredWorkersAndLargerPlansReuseThem() {
        AtomicInteger creations = new AtomicInteger();
        // childValue 在创建线程时由父线程调用。只统计创建次数，不向工作线程传递值。
        InheritableThreadLocal<String> marker = new InheritableThreadLocal<String>() {
            @Override protected String childValue(String value) {
                creations.incrementAndGet();
                return null;
            }
        };
        marker.set("init");
        try (NodeWorkers.Pool shared = new NodeWorkers.Pool(3, 0)) {
            assertEquals(0, creations.get());
            new NodeWorkers(2, shared);
            assertEquals(1, creations.get());
            NodeWorkers workers = new NodeWorkers(8, shared);
            assertEquals(3, creations.get());
            new NodeWorkers(3, shared);
            assertEquals(3, creations.get());

            marker.set("request");
            Thread caller = Thread.currentThread();
            Set<Thread> threads = ConcurrentHashMap.newKeySet();
            CountDownLatch entered = new CountDownLatch(4);
            workers.execute(Arrays.asList(0, 1, 2, 3), index -> {
                Thread thread = Thread.currentThread();
                threads.add(thread);
                entered.countDown();
                await(entered);
                if (thread != caller) {
                    assertTrue(thread.isDaemon());
                    assertNull(marker.get());
                }
            });
            assertEquals(4, threads.size());
            assertTrue(threads.contains(caller));
            assertEquals(3, creations.get());
        } finally {
            marker.remove();
        }
    }

    @Test public void failedPoolExpansionCanBeRetriedWithoutLosingExistingWorker() {
        InheritableThreadLocal<String> marker = new InheritableThreadLocal<String>() {
            @Override protected String childValue(String value) {
                throw new IllegalStateException("creation rejected");
            }
        };
        try (NodeWorkers.Pool shared = new NodeWorkers.Pool(2, 1)) {
            marker.set("fail");
            try {
                assertThrows(IllegalStateException.class, () -> new NodeWorkers(3, shared));
            } finally {
                marker.remove();
            }
            CountDownLatch entered = new CountDownLatch(3);
            new NodeWorkers(3, shared).execute(Arrays.asList(0, 1, 2), index -> {
                entered.countDown();
                await(entered);
            });
        }
    }

    @Test public void concurrentFailuresAreJoinedAndFirstPlanIndexWins() {
        CountDownLatch both = new CountDownLatch(2);
        AtomicInteger finished = new AtomicInteger();
        NodeWorkers workers = new NodeWorkers(2, pool);
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> workers.execute(Arrays.asList(3, 5, 7), index -> {
                    both.countDown();
                    await(both);
                    finished.incrementAndGet();
                    throw new IllegalStateException("fail-" + index);
                }));
        assertEquals("fail-3", error.getMessage());
        assertEquals(2, finished.get());
    }

    @Test public void busyEngineFallsBackToCallerWithoutQueueingNestedWork() {
        // 全局还有空闲名额，单引擎的配额已经用尽。
        try (NodeWorkers.Pool spare = new NodeWorkers.Pool(2)) {
            NodeWorkers workers = new NodeWorkers(2, spare);
            assertNestedFallback(workers, workers);
        }
    }

    @Test public void busyPoolFallsBackAcrossEnginesAndRestoresBothPermits() {
        NodeWorkers first = new NodeWorkers(2, pool);
        NodeWorkers second = new NodeWorkers(2, pool);
        assertNestedFallback(first, second);
        // 不等待上一轮的工作线程重新进入 poll，连续交接也应能并行。
        for (int i = 0; i < 100; i++) {
            CountDownLatch both = new CountDownLatch(2);
            (i % 2 == 0 ? first : second).execute(Arrays.asList(0, 1), index -> {
                both.countDown();
                await(both);
            });
        }
    }

    private static void assertNestedFallback(NodeWorkers workers, NodeWorkers nested) {
        Thread caller = Thread.currentThread();
        CountDownLatch helper = new CountDownLatch(1);
        CountDownLatch nestedDone = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        workers.execute(Arrays.asList(0, 1), index -> {
            if (Thread.currentThread() == caller) {
                await(helper);
                try {
                    nested.execute(Arrays.asList(2, 3, 4), inner -> {
                        assertSame(caller, Thread.currentThread());
                        calls.incrementAndGet();
                    });
                } finally {
                    nestedDone.countDown();
                }
            } else {
                helper.countDown();
                await(nestedDone);
            }
        });
        assertEquals(3, calls.get());
    }

    @Test public void reusedWorkerDoesNotInheritRequestStateOrClassLoader() {
        InheritableThreadLocal<String> request = new InheritableThreadLocal<String>();
        Thread caller = Thread.currentThread();
        ClassLoader previous = caller.getContextClassLoader();
        AtomicReference<Thread> worker = new AtomicReference<Thread>();
        try {
            caller.setContextClassLoader(new ClassLoader(previous) {});
            for (String id : Arrays.asList("first", "second")) {
                request.set(id);
                CountDownLatch both = new CountDownLatch(2);
                new NodeWorkers(2, pool).execute(Arrays.asList(0, 1), index -> {
                    both.countDown();
                    await(both);
                    if (Thread.currentThread() == caller) {
                        assertEquals(id, request.get());
                    } else {
                        worker.compareAndSet(null, Thread.currentThread());
                        assertSame(worker.get(), Thread.currentThread());
                        assertNull(request.get());
                        assertSame(NodeWorkers.class.getClassLoader(), Thread.currentThread().getContextClassLoader());
                    }
                });
            }
            assertNotNull(worker.get());
        } finally {
            request.remove();
            caller.setContextClassLoader(previous);
        }
    }

    @Test public void workerErrorWinsOverCallerExceptionAndDoesNotLeakPermits() {
        Thread caller = Thread.currentThread();
        NodeWorkers workers = new NodeWorkers(2, pool);
        CountDownLatch both = new CountDownLatch(2);
        AssertionError fatal = new AssertionError("helper");
        assertSame(fatal, assertThrows(AssertionError.class, () ->
                workers.execute(Arrays.asList(0, 1), index -> {
                    both.countDown();
                    await(both);
                    if (Thread.currentThread() == caller) throw new IllegalStateException("caller");
                    throw fatal;
                })));
        assertNestedFallback(workers, workers);
    }

    @Test public void interruptWaitsForInFlightWorkAndPreservesFlag() throws Exception {
        NodeWorkers workers = new NodeWorkers(2, pool);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean workerDone = new AtomicBoolean();
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread caller = new Thread(() -> {
            Thread owner = Thread.currentThread();
            try {
                workers.execute(Arrays.asList(0, 1, 2), index -> {
                    if (Thread.currentThread() == owner) {
                        await(workerStarted);
                        owner.interrupt();
                        release.countDown();
                    } else {
                        workerStarted.countDown();
                        await(release);
                        workerDone.set(true);
                    }
                });
            } catch (Throwable e) {
                failure.set(e);
                interrupted.set(Thread.currentThread().isInterrupted() && workerDone.get());
            }
        });
        caller.start();
        caller.join(10000);
        assertFalse(caller.isAlive());
        assertTrue(String.valueOf(failure.get()), failure.get() instanceof CancellationException);
        assertTrue(interrupted.get());
    }
}
