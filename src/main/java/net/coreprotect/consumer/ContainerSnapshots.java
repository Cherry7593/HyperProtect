package net.coreprotect.consumer;

import java.util.ArrayDeque;
import java.util.Iterator;
import org.bukkit.inventory.ItemStack;

/** FIFO of non-null snapshots. Caller holds the transaction stripe or the map's per-key compute lock. */
public final class ContainerSnapshots {
    private final ArrayDeque<ItemStack[]> queue = new ArrayDeque<>(2);

    public void add(ItemStack[] snapshot) { queue.addLast(snapshot); }
    public ItemStack[] first() { return queue.peekFirst(); }
    public ItemStack[] last() { return queue.peekLast(); }
    public int size() { return queue.size(); }
    public boolean isEmpty() { return queue.isEmpty(); }

    public ItemStack[] remove(int index) {
        if (index == 0) return queue.pollFirst();
        if (index < 0 || index >= queue.size()) return null;
        if (index == queue.size() - 1) return queue.removeLast();
        // Only failure recovery can discard a snapshot from the middle.
        Iterator<ItemStack[]> it = queue.iterator();
        for (int i = 0; i < index; i++) it.next();
        ItemStack[] removed = it.next();
        it.remove();
        return removed;
    }
}
