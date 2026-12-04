package net.coreprotect.consumer;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import java.util.concurrent.*;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import net.coreprotect.config.ConfigHandler;

class ContainerQueueConcurrencyTest {
    @Test
    void independentContainersAndASharedContainerDoNotLoseSequencesOrSnapshots() throws Exception {
        int workers=8, count=4000;
        String shared="shared-"+UUID.randomUUID();
        Set<Integer> ids=ConcurrentHashMap.newKeySet();
        var executor=Executors.newFixedThreadPool(workers);
        var start=new CountDownLatch(1);
        var jobs=new ArrayList<Future<?>>();
        long began=System.nanoTime();
        try {
            for(int t=0;t<workers;t++) jobs.add(executor.submit(()->{
                String own=UUID.randomUUID().toString();
                start.await();
                try {
                    for(int i=0;i<count;i++) {
                        ItemStack[] snapshot=new ItemStack[0];
                        Queue.addForceContainer(own,snapshot);
                        assertSame(snapshot,Queue.pollForceContainer(own));
                        Queue.addForceContainer(shared,snapshot);
                        assertTrue(ids.add(Queue.getChestId(shared)));
                    }
                } finally {Queue.removeForceContainer(own);}
                return null;
            }));
            start.countDown();
            for(var job:jobs) job.get(30,TimeUnit.SECONDS);
            assertEquals(workers*count, Queue.getForceContainerSize(shared));
            assertEquals(workers*count-1, Collections.max(ids));
            assertEquals(0,Collections.min(ids));
            assertNotNull(Queue.pollForceContainer(shared,17));
            assertEquals(workers*count-1,Queue.getForceContainerSize(shared));
            System.out.printf(Locale.ROOT,"QUEUE %d concurrent iterations (4 operations each): %.2fms%n",workers*count,(System.nanoTime()-began)/1e6);
        } finally {
            executor.shutdownNow(); Queue.removeForceContainer(shared); ConfigHandler.loggingChest.remove(shared);
        }
    }
}
