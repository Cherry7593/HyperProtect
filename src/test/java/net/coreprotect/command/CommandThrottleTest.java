package net.coreprotect.command;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class CommandThrottleTest {

    @AfterEach
    void tearDown() {
        CommandThrottle.resetNanoTimeSupplierForTesting();
        CommandThrottle.clear();
    }

    @Test
    void lookupAcquireCooldownAndCancel() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        CommandThrottle.setNanoTimeSupplierForTesting(clock::get);

        CommandThrottle.Claim claim = CommandThrottle.tryAcquire("Alice", 100L);
        assertNotNull(claim);
        assertTrue(CommandThrottle.isThrottled("Alice", 100L));
        assertNull(CommandThrottle.tryAcquire("Alice", 100L));

        claim.close();
        assertTrue(CommandThrottle.isThrottled("Alice", 100L));

        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(101L));
        assertFalse(CommandThrottle.isThrottled("Alice", 100L));

        CommandThrottle.Claim second = CommandThrottle.tryAcquire("Alice", 100L);
        assertNotNull(second);
        second.cancel();
        assertFalse(CommandThrottle.isThrottled("Alice", 100L));
    }

    @Test
    void teleportThrottleAndForgetPlayer() {
        AtomicLong clock = new AtomicLong(5_000_000_000L);
        CommandThrottle.setNanoTimeSupplierForTesting(clock::get);

        assertFalse(CommandThrottle.isTeleportThrottled("Bob", 500L));
        CommandThrottle.recordTeleport("Bob");
        assertTrue(CommandThrottle.isTeleportThrottled("Bob", 500L));

        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(501L));
        assertFalse(CommandThrottle.isTeleportThrottled("Bob", 500L));

        CommandThrottle.recordTeleport("Bob");
        CommandThrottle.forgetPlayer("Bob");
        assertFalse(CommandThrottle.isTeleportThrottled("Bob", 500L));
    }

    @Test
    void concurrentAcquireAllowsOnlyOneActiveClaim() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger acquired = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await(5, TimeUnit.SECONDS);
                    CommandThrottle.Claim claim = CommandThrottle.tryAcquire("SharedUser", 100L);
                    if (claim != null) {
                        acquired.incrementAndGet();
                    }
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                finally {
                    done.countDown();
                }
            });
        }

        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        pool.shutdownNow();

        assertEquals(1, acquired.get());
    }

    private static void assertEquals(int expected, int actual) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual);
    }
}
