package com.example.featuredag.runtime;

import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class AsyncRuntimeObserverConcurrencyTest {
    @Test
    public void closeDrainsWithNonBlockingPollWithoutWaitingPollInterval() throws Exception {
        for (int round = 0; round < 20; round++) {
            final AtomicInteger exportedItems = new AtomicInteger();
            final AsyncRuntimeObserver observer = new AsyncRuntimeObserver(
                    32,
                    4,
                    Duration.ofSeconds(30),
                    batch -> exportedItems.addAndGet(batch.size()));
            final AtomicBoolean stop = new AtomicBoolean();
            final AtomicInteger submitted = new AtomicInteger();
            final CountDownLatch started = new CountDownLatch(1);
            Thread producer = new Thread(new Runnable() {
                @Override
                public void run() {
                    started.countDown();
                    int seq = 0;
                    while (!stop.get()) {
                        observer.onExecutionCompleted(sampleDiagnostics("r" + seq++));
                        submitted.incrementAndGet();
                    }
                }
            });
            producer.start();
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS));
                Thread.yield();
                long startNanos = System.nanoTime();
                boolean closedCleanly = observer.close(Duration.ofSeconds(2));
                long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                assertTrue("close should drain promptly without waiting 30s pollInterval", closedCleanly);
                assertTrue("close took too long: " + elapsedMillis + "ms", elapsedMillis < 2000L);
            } finally {
                stop.set(true);
                producer.join(2000L);
                observer.close(Duration.ofSeconds(2));
            }
            observer.onExecutionCompleted(sampleDiagnostics("after-close"));
            submitted.incrementAndGet();

            AsyncObserverStats stats = observer.stats();
            assertEquals(0, stats.pending());
            assertEquals(stats.accepted(), stats.exported() + stats.exportFailures());
            assertEquals(exportedItems.get(), stats.exported());
            assertEquals(submitted.get(), stats.accepted() + stats.dropped());
        }
    }

    @Test
    public void concurrentStatsSnapshotsKeepExportedPlusFailuresWithinAcceptedAndConsistentPending() throws Exception {
        final AtomicInteger batchCounter = new AtomicInteger();
        final AsyncRuntimeObserver observer = new AsyncRuntimeObserver(
                16,
                4,
                Duration.ofMillis(50),
                batch -> {
                    if ((batchCounter.incrementAndGet() & 1) == 0) {
                        throw new RuntimeException("simulated sink failure");
                    }
                });
        final int producerCount = 4;
        final int perProducer = 500;
        final CountDownLatch startGate = new CountDownLatch(1);
        final CountDownLatch producersDone = new CountDownLatch(producerCount);
        final AtomicBoolean stopReader = new AtomicBoolean();
        final AtomicReference<Throwable> readerError = new AtomicReference<Throwable>();

        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    while (!stopReader.get()) {
                        AsyncObserverStats s = observer.stats();
                        long completed = s.exported() + s.exportFailures();
                        if (completed > s.accepted()) {
                            throw new AssertionError("completed > accepted: " + s);
                        }
                        if (s.accepted() - completed != s.pending()) {
                            throw new AssertionError("inconsistent pending: " + s);
                        }
                    }
                } catch (Throwable error) {
                    readerError.compareAndSet(null, error);
                }
            }
        });
        Thread[] producers = new Thread[producerCount];
        for (int p = 0; p < producerCount; p++) {
            final int id = p;
            producers[p] = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        startGate.await();
                        for (int i = 0; i < perProducer; i++) {
                            observer.onExecutionCompleted(sampleDiagnostics("p" + id + "-" + i));
                        }
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } finally {
                        producersDone.countDown();
                    }
                }
            });
            producers[p].start();
        }

        reader.start();
        try {
            startGate.countDown();
            assertTrue(producersDone.await(5, TimeUnit.SECONDS));
            assertTrue(observer.awaitDrained(Duration.ofSeconds(5)));

            // awaitDrained must not close the observer.
            observer.onExecutionCompleted(sampleDiagnostics("post-drain"));
            assertTrue(observer.awaitDrained(Duration.ofSeconds(5)));
            assertTrue(observer.close(Duration.ofSeconds(5)));
        } finally {
            stopReader.set(true);
            reader.join(2000L);
            for (Thread producer : producers) {
                producer.join(2000L);
            }
            observer.close(Duration.ofSeconds(2));
        }

        assertNull("Concurrent stats invariant violated: " + readerError.get(), readerError.get());
        AsyncObserverStats finalStats = observer.stats();
        assertEquals(0, finalStats.pending());
        assertEquals(finalStats.accepted(), finalStats.exported() + finalStats.exportFailures());
        assertEquals(producerCount * perProducer + 1L, finalStats.accepted() + finalStats.dropped());
        assertTrue(finalStats.exported() > 0);
        assertTrue(finalStats.exportFailures() > 0);
    }

    @Test
    public void requestThreadNeverBlocksOnSinkAndDropsWhenQueueIsFull() throws Exception {
        final CountDownLatch sinkEntered = new CountDownLatch(1);
        final CountDownLatch releaseSink = new CountDownLatch(1);
        final AtomicInteger exportedItems = new AtomicInteger();
        AsyncRuntimeObserver observer = new AsyncRuntimeObserver(
                2,
                1,
                Duration.ofSeconds(10),
                batch -> {
                    sinkEntered.countDown();
                    try {
                        releaseSink.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    exportedItems.addAndGet(batch.size());
                });
        try {
            observer.onExecutionCompleted(sampleDiagnostics("in-flight"));
            assertTrue(sinkEntered.await(2, TimeUnit.SECONDS));

            // Queue capacity is 2; 2 accepted and 3 dropped immediately without waiting on sink.
            for (int i = 0; i < 5; i++) {
                observer.onExecutionCompleted(sampleDiagnostics("extra-" + i));
            }
            AsyncObserverStats blockedStats = observer.stats();
            assertEquals(3L, blockedStats.accepted());
            assertEquals(3L, blockedStats.dropped());
            assertEquals(0L, blockedStats.exported());
            assertEquals(0L, blockedStats.exportFailures());
            assertEquals(3, blockedStats.pending());
            assertFalse(observer.awaitDrained(Duration.ofMillis(20)));

            releaseSink.countDown();
            assertTrue(observer.awaitDrained(Duration.ofSeconds(2)));
            assertTrue(observer.close(Duration.ofSeconds(2)));

            AsyncObserverStats doneStats = observer.stats();
            assertEquals(3L, doneStats.accepted());
            assertEquals(3L, doneStats.dropped());
            assertEquals(3L, doneStats.exported());
            assertEquals(0L, doneStats.exportFailures());
            assertEquals(0, doneStats.pending());
            assertEquals(3, exportedItems.get());
        } finally {
            releaseSink.countDown();
            observer.close(Duration.ofSeconds(2));
        }
    }

    private static ExecutionDiagnostics sampleDiagnostics(String executionId) {
        return new ExecutionDiagnostics(
                "plan-1",
                "fs",
                "1",
                executionId,
                ExecutionEnvironment.ONLINE,
                ExecutionStatus.SUCCESS,
                ExecutionPhase.NONE,
                null,
                true,
                false,
                ObservationDetailLevel.BASIC,
                10L,
                2L,
                6L,
                2L,
                1,
                1,
                0,
                0,
                0L,
                0,
                1,
                1,
                0,
                Collections.<CacheKind, CacheStats>emptyMap(),
                Collections.<NodeExecutionSnapshot>emptyList());
    }
}
