package net.coreprotect.command.lookup;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.utility.MaterialUtils;

class InventoryTypeNameTest {
    @Test
    void inventoryRowsKeepHistoricalCustomKeysAndVanillaDataNames() {
        int id = 17201;
        String previous = ConfigHandler.materialsReversed.put(id, "retired:gem/ruby");
        try {
            assertEquals("retired:gem/ruby", StandardLookupThread.inventoryTypeName(MaterialUtils.getType(id), id, 0));
            assertEquals("granite", StandardLookupThread.inventoryTypeName(Material.STONE, id, 1));
        }
        finally {
            if (previous == null) {
                ConfigHandler.materialsReversed.remove(id);
            }
            else {
                ConfigHandler.materialsReversed.put(id, previous);
            }
        }
    }
}
