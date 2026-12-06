package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.SQLException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

class PostgresHiLoSequenceTest {

    @Test
    void prefetchesInBlocksOf1000WithMinimalRoundTrips() throws SQLException {
        PostgresHiLoSequence hiLo = new PostgresHiLoSequence(1000);
        AtomicInteger dbFetches = new AtomicInteger();
        AtomicLong seqValue = new AtomicLong(0L);
        PostgresHiLoSequence.NextValFetcher fetcher = seq -> {
            dbFetches.incrementAndGet();
            return seqValue.addAndGet(1000L);
        };

        for (long expected = 1L; expected <= 2500L; expected++) {
            assertEquals(expected, hiLo.nextId("co_block_rowid_seq", fetcher));
        }
        assertEquals(3, dbFetches.get());
    }

    @Test
    void concurrentAllocationProducesStrictlyUniqueIds() throws Exception {
        PostgresHiLoSequence hiLo = new PostgresHiLoSequence(1000);
        AtomicLong seqValue = new AtomicLong(0L);
        PostgresHiLoSequence.NextValFetcher fetcher = seq -> seqValue.addAndGet(1000L);

        int threads = 8;
        int perThread = 500;
        Set<Long> seen = ConcurrentHashMap.newKeySet();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch done = new CountDownLatch(threads);

        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                try {
                    for (int i = 0; i < perThread; i++) {
                        seen.add(hiLo.nextId("co_container_rowid_seq", fetcher));
                    }
                }
                catch (SQLException e) {
                    throw new RuntimeException(e);
                }
                finally {
                    done.countDown();
                }
            });
        }
        done.await(10, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertEquals(threads * perThread, seen.size());
    }
}
