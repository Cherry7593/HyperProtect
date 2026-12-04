package net.coreprotect.utility;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

class SharedContainerStateTest {
    @Test
    void unchangedSlotsAreSharedButChangedSlotsAreDetached() {
        var unchanged = mock(ItemStack.class);
        var added = mock(ItemStack.class);
        var copy = mock(ItemStack.class);
        when(added.clone()).thenReturn(copy);
        ItemStack[] previous = {unchanged, null, unchanged};
        assertSame(previous, ItemUtils.getSharedContainerState(previous.clone(), previous));
        ItemStack[] next = ItemUtils.getSharedContainerState(new ItemStack[]{unchanged, added, null}, previous);
        assertNotSame(previous, next);
        assertArrayEquals(new ItemStack[]{unchanged, copy, null}, next);
        assertArrayEquals(new ItemStack[]{unchanged, null, unchanged}, previous);
        verify(unchanged, never()).clone();
    }
}
