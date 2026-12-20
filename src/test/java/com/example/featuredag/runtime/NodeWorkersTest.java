package com.example.featuredag.runtime;

import org.junit.Test;

import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class NodeWorkersTest {
    private static void await(CountDownLatch latch) {
        try {
            assertTrue("worker did not reach barrier", latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test public void concurrentFailuresAreJoinedAndFirstPlanIndexWins() {
        CountDownLatch both = new CountDownLatch(2);
        AtomicInteger finished = new AtomicInteger();
        NodeWorkers workers = new NodeWorkers(2);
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
        NodeWorkers workers = new NodeWorkers(2);
        Thread caller = Thread.currentThread();
        CountDownLatch helper = new CountDownLatch(1);
        CountDownLatch nestedDone = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        workers.execute(Arrays.asList(0, 1), index -> {
            if (Thread.currentThread() == caller) {
                await(helper);
                try {
                    workers.execute(Arrays.asList(2, 3, 4), inner -> {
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

    @Test public void interruptWaitsForInFlightWorkAndPreservesFlag() throws Exception {
        NodeWorkers workers = new NodeWorkers(2);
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
