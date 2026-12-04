package net.coreprotect.paper;

import org.bukkit.entity.CopperGolem;
import org.bukkit.entity.Entity;

public class Paper_v1_21_11 extends PaperHandler {
    @Override
    public boolean isCopperGolemInteracting(Entity entity) {
        if (!(entity instanceof CopperGolem golem)) {
            return false;
        }
        CopperGolem.State state = golem.getGolemState();
        return state == CopperGolem.State.GETTING_ITEM || state == CopperGolem.State.DROPPING_ITEM;
    }
}
