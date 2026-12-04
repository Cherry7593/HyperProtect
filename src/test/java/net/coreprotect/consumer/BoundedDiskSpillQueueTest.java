package net.coreprotect.consumer;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.coreprotect.consumer.BoundedDiskSpillQueue.OfferOutcome;
import net.coreprotect.consumer.process.Process;

class BoundedDiskSpillQueueTest {

    private static ConsumerRecord makeRecord(int id, String user, int action, String payload) {
        Object[] data = new Object[] { id, action, Material.STONE, 0, null, 0, 0, "minecraft:stone" };
        return new ConsumerRecord(id, data, new String[] { user, null }, payload);
    }

    @Test
    void mpscDiskSpillAndAutomaticRecoveryPreservesAllRecords(@TempDir Path tempDir) {
        // Small 32-record in-memory cap + 1 MB spill directory to force spilling
        BoundedDiskSpillQueue queue = new BoundedDiskSpillQueue(32, tempDir, 1024 * 1024L);

        int total = 200;
        int memCount = 0;
        int spillCount = 0;
        for (int i = 1; i <= total; i++) {
            OfferOutcome outcome = queue.offer(makeRecord(i, "Alice", Process.BLOCK_PLACE, "payload-" + i), false, true);
            if (outcome == OfferOutcome.ENQUEUED_MEMORY) {
                memCount++;
            }
            else if (outcome == OfferOutcome.SPILLED_DISK) {
                spillCount++;
            }
        }

        assertTrue(memCount >= 16, "First batch should land in MPSC memory queue");
        assertTrue(spillCount > 100, "Overflow records must spill to disk, spilled=" + spillCount);
        assertEquals(spillCount, queue.spilledSize());
        assertEquals(total, queue.totalPendingCount());

        // Drain all records and verify every single ID 1..200 is recovered intact!
        List<ConsumerRecord> drained = new ArrayList<>();
        int guard = 0;
        while (!queue.isEmpty() && guard++ < 50) {
            queue.drainTo(drained::add, 16);
        }

        assertEquals(total, drained.size(), "All in-memory and disk-spilled records must be recovered");
        assertEquals(0L, queue.spilledSize(), "Spill count must drop to 0 after recovery");
        assertEquals(spillCount, queue.recoveredCount());

        Set<Integer> recoveredIds = new HashSet<>();
        for (ConsumerRecord r : drained) {
            recoveredIds.add(r.id());
            assertEquals("Alice", r.actor());
            assertEquals("payload-" + r.id(), r.object());
        }
        assertEquals(total, recoveredIds.size());
    }

    @Test
    void extremeDiskFullShedsMachineEventsFirstAndNeverDropsPlayerEvents(@TempDir Path tempDir) {
        // Tiny memory cap (16) and ZERO spill budget (simulates full disk!)
        BoundedDiskSpillQueue queue = new BoundedDiskSpillQueue(16, tempDir, 0L);

        // Fill in-memory MPSC queue completely
        for (int i = 1; i <= 16; i++) {
            assertEquals(OfferOutcome.ENQUEUED_MEMORY,
                    queue.offer(makeRecord(i, "#hopper", Process.BLOCK_PLACE, "fill-" + i), false, false));
        }

        // Now queue is full and disk is full:
        // 1. Machine '#' events MUST be shed cleanly (no OOM, no blocking)
        for (int i = 100; i < 150; i++) {
            assertEquals(OfferOutcome.DROPPED_MACHINE_OVERLOAD,
                    queue.offer(makeRecord(i, "#dispenser", Process.BLOCK_PLACE, "spam-" + i), false, false));
        }
        assertEquals(50L, queue.droppedMachineCount());

        // 2. Real player events MUST NEVER be dropped even under disk-full overload!
        for (int i = 200; i < 210; i++) {
            OfferOutcome outcome = queue.offer(makeRecord(i, "RealPlayer", Process.BLOCK_BREAK, "grief-" + i), false, true);
            assertNotEquals(OfferOutcome.DROPPED_MACHINE_OVERLOAD, outcome, "Player events must NEVER be dropped");
        }

        List<ConsumerRecord> drained = new ArrayList<>();
        queue.drainTo(drained::add, 100);
        long playerRecords = drained.stream().filter(r -> "RealPlayer".equals(r.actor())).count();
        assertEquals(10L, playerRecords, "All 10 player events must survive disk-full overload");
    }

    @Test
    void multiProducerLockFreeConcurrencyAndHeapProportionalCapacity(@TempDir Path tempDir) throws Exception {
        // Heap-proportional capacity scaling checks
        int smallCap = BoundedDiskSpillQueue.computeHeapScaledCapacity(2L * 1024 * 1024 * 1024, 0.0015, 32, 512);
        int largeCap = BoundedDiskSpillQueue.computeHeapScaledCapacity(160L * 1024 * 1024 * 1024, 0.0015, 32, 512);
        assertTrue(largeCap > smallCap, "160G heap must allocate proportionally larger queue capacity than 2G heap");
        assertEquals(Integer.highestOneBit(smallCap), smallCap, "Capacity must be power-of-2");
        assertEquals(Integer.highestOneBit(largeCap), largeCap, "Capacity must be power-of-2");

        // Multi-producer concurrent stress test (8 producer threads -> 1 consumer)
        BoundedDiskSpillQueue queue = new BoundedDiskSpillQueue(16384, tempDir, 16 * 1024 * 1024L);
        int producers = 8;
        int perProducer = 1000;
        ExecutorService pool = Executors.newFixedThreadPool(producers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        for (int p = 0; p < producers; p++) {
            final int pid = p;
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perProducer; i++) {
                        int id = pid * perProducer + i + 1;
                        queue.offer(makeRecord(id, "Player" + pid, Process.BLOCK_BREAK, "p" + id), false, true);
                    }
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }

        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdownNow();

        List<ConsumerRecord> drained = new ArrayList<>();
        while (!queue.isEmpty()) {
            queue.drainTo(drained::add, 512);
        }
        assertEquals(producers * perProducer, drained.size(), "Lock-free MPSC must not lose a single record across 8 producers");
    }

    @Test
    void claimLookupPauseDoesNotBlockOrPauseConsumer() throws Exception {
        Consumer.initialize();
        assertTrue(Consumer.claimLookupPause(), "claimLookupPause must return true immediately when persistence active");
        assertFalse(Consumer.isPaused, "claimLookupPause must NOT pause the Consumer write pipeline");

        // Consumer thread claiming pause still works, and external Lookup calling releaseOperationPause cannot steal it
        assertTrue(Consumer.tryClaimConsumerPause());
        assertTrue(Consumer.isPaused);

        Thread lookupThread = new Thread(Consumer::releaseOperationPause);
        lookupThread.start();
        lookupThread.join(2000L);
        assertTrue(Consumer.isPaused, "External Lookup releaseOperationPause must not release Consumer's own pause lock");

        Consumer.releaseOperationPause();
        assertFalse(Consumer.isPaused);
    }
}
