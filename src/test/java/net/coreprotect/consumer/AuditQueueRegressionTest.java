package net.coreprotect.consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.*;
import org.bukkit.block.BlockState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AuditQueueRegressionTest {
    private static ConsumerRecord record(int id, Object object) {
        return new ConsumerRecord(id, new Object[]{id}, new String[]{"Player"}, object);
    }
    @Test void diskAndLiveFallbackRetainAdmissionOrder(@TempDir Path dir) {
        var queue = new BoundedDiskSpillQueue(16, dir, 8192);
        for (int i=0;i<16;i++) queue.offer(record(i,"fill"), false, true);
        assertEquals(BoundedDiskSpillQueue.OfferOutcome.SPILLED_DISK, queue.offer(record(16,"disk"), false, true));
        BlockState live = mock(BlockState.class);
        queue.offer(record(17,live), false, true);
        List<ConsumerRecord> output = new ArrayList<>();
        queue.drainTo(output::add, 4);
        assertEquals(BoundedDiskSpillQueue.OfferOutcome.SPILLED_DISK, queue.offer(record(18,"next"), false, true));
        queue.drainTo(output::add, 64);
        assertEquals(19,output.size());
        for (int i=0;i<output.size();i++) assertEquals(i, output.get(i).id());
        assertSame(live, output.get(17).object());
        assertEquals(0, queue.currentSpillBytes());
        assertTrue(queue.isEmpty());
    }
    @Test void sharedCommandAdmissionStoresOnlySanitizedPayload(@TempDir Path dir) {
        var previous = Consumer.getIngestQueue();
        var queue = new BoundedDiskSpillQueue(16,dir,8192);
        Consumer.setIngestQueue(queue);
        try {
            var player = mock(org.bukkit.entity.Player.class);
            when(player.getName()).thenReturn("Alice");
            var loc = new org.bukkit.Location(mock(org.bukkit.World.class),1,2,3);
            assertTrue(Queue.queuePlayerCommand(player,"/login example",1,loc));
            assertTrue(Queue.queuePlayerCommand(player,"/say hello",1,loc));
            List<String> log = new ArrayList<>();
            queue.drainTo(row -> log.add(QueuePayload.detail(row.object())),2);
            assertEquals(List.of("/login <redacted>","/say hello"),log);
        } finally {Consumer.setIngestQueue(previous);}
    }
    @Test void strictFrameAndBoundedAdmission(@TempDir Path dir) {
        byte[] frame = BoundedDiskSpillQueue.encodeRecord(record(1,"ok"));
        assertNotNull(BoundedDiskSpillQueue.decodeRecord(frame));
        ByteBuffer.wrap(frame).putInt(20, 4097);
        assertNull(BoundedDiskSpillQueue.decodeRecord(frame));
        var q = new BoundedDiskSpillQueue(16, dir, 0);
        for (int i=0;i<32;i++) q.offer(record(i,"ok"), false, true);
        assertThrows(IllegalStateException.class, () -> q.offer(record(32,"full"), false,true));
        assertEquals(32, q.drainTo(r -> {}, 64));
    }
}
