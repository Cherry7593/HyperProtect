package net.coreprotect.consumer;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

class ContainerSnapshotsTest {
    @Test
    void discardOnlyRemovesRequestedSnapshotAndKeepsOrder() {
        var fifo = new ContainerSnapshots();
        var snapshots = new ItemStack[8][0];
        for (var snapshot : snapshots) fifo.add(snapshot);
        assertNull(fifo.remove(-1));
        assertNull(fifo.remove(8));
        assertSame(snapshots[4], fifo.remove(4));
        assertSame(snapshots[7], fifo.last());
        for (int i = 0; i < snapshots.length; i++) {
            if (i == 4) continue;
            assertSame(snapshots[i], fifo.first());
            assertSame(snapshots[i], fifo.remove(0));
        }
        assertTrue(fifo.isEmpty());
        assertNull(fifo.remove(0));
    }

    // Sub-operation only. Fill and correctness checks are outside the timed drain.
    @Test
    @EnabledIfSystemProperty(named = "hyperprotect.snapshotBench", matches = "true")
    void benchmarkBacklogDrain() {
        for (int i = 0; i < 8; i++) measure(4096, (i & 1) == 0);
        for (int n : new int[]{64, 4096, 131072}) {
            long[] old = new long[7], fifo = new long[7];
            for (int i = 0; i < old.length; i++) {
                boolean first = (i & 1) == 0;
                (first ? old : fifo)[i] = measure(n, first);
                (first ? fifo : old)[i] = measure(n, !first);
            }
            Arrays.sort(old); Arrays.sort(fifo);
            System.out.printf(Locale.ROOT, "SNAPSHOT drain %,d: old=%.3fms fifo=%.3fms ratio=%.1fx%n",
                    n, old[3] / 1e6, fifo[3] / 1e6, (double)old[3] / fifo[3]);
        }
    }

    private static long measure(int n, boolean baseline) {
        var old = new ArrayList<ItemStack[]>(n);
        var queue = new ContainerSnapshots();
        var input = new ItemStack[16][];
        for (int i = 0; i < input.length; i++) input[i] = new ItemStack[i];
        for (int i = 0; i < n; i++) {
            if (baseline) old.add(input[i & 15]); else queue.add(input[i & 15]);
        }
        long sum = 0, start = System.nanoTime();
        if (baseline) for (int i = 0; i < n; i++) sum += old.remove(0).length;
        else for (int i = 0; i < n; i++) sum += queue.remove(0).length;
        long elapsed = System.nanoTime() - start;
        assertEquals((long)n / 16 * 120, sum);
        return elapsed;
    }
}
