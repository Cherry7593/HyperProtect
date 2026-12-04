package net.coreprotect.database.rollback;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.ArrayList;
import java.util.List;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

class SignSliceTest {
    @Test
    void expiredSliceMakesProgressThenResumesWithoutRevisitingRows() {
        World world = mock(World.class);
        var rows = new ArrayList<Object[]>();
        for (int x : List.of(7, 8, 9)) {
            Object[] row = new Object[16];
            row[3] = x; row[4] = 64; row[5] = 0; row[9] = 1; // already rolled back: no publication
            rows.add(row);
        }
        int n = RollbackSignHandler.processSlice(world, rows, 0, "Tester", null, null, System.nanoTime() - 1);
        assertEquals(1, n);
        verify(world).getBlockAt(7, 64, 0);
        verifyNoMoreInteractions(world);
        rows.subList(0, n).clear();
        assertEquals(2, RollbackSignHandler.processSlice(world, rows, 0, "Tester", null, null, Long.MAX_VALUE));
        verify(world).getBlockAt(8, 64, 0);
        verify(world).getBlockAt(9, 64, 0);
        verifyNoMoreInteractions(world);
    }
}
