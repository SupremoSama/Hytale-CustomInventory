package com.supremosan.custominventory.ui;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.protocol.packets.interface_.CustomPageLifetime;
import com.hypixel.hytale.protocol.packets.interface_.Page;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.entity.entities.player.pages.BasicCustomUIPage;
import com.hypixel.hytale.server.core.ui.ItemGridSlot;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.supremosan.custominventory.CustomInventoryPlugin;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * When the client closes the inventory itself (Esc) over an item, the item's tooltip stays on screen. This page puts an
 * empty slot under the mouse for a moment, which should take the tooltip down, then closes.
 */
public final class TooltipSweepPage extends BasicCustomUIPage {
    private static final HytaleLogger LOGGER = HytaleLogger.forEnclosingClass();
    private static final long CLOSE_DELAY_MILLIS = 120;

    private TooltipSweepPage(PlayerRef playerRef) {
        super(playerRef, CustomPageLifetime.CanDismiss);
    }

    @Override
    public void build(UICommandBuilder commands) {
        commands.append("Inventory/TooltipSweep.ui");
        commands.set("#TooltipSweep.Slots", new ItemGridSlot[]{new ItemGridSlot()});
    }

    /** World thread only. Does nothing when another page is open. */
    public static void open(Ref<EntityStore> ref, Store<EntityStore> store, PlayerRef playerRef) {
        var player = store.getComponent(ref, Player.getComponentType());
        if (player == null || player.getPageManager().getCustomPage() != null) return;
        var page = new TooltipSweepPage(playerRef);
        try {
            player.getPageManager().openCustomPage(ref, store, page);
        } catch (RuntimeException failure) {
            LOGGER.atWarning().withCause(failure).log("Failed to clear the item tooltip");
            return;
        }
        var world = store.getExternalData().getWorld();
        Runnable close = () -> world.execute(() -> page.closeIfOpen(ref, store));
        try {
            CustomInventoryPlugin.get().getTaskRegistry().schedule(close, CLOSE_DELAY_MILLIS, TimeUnit.MILLISECONDS);
        } catch (IllegalStateException | RejectedExecutionException pluginStopped) {
            page.closeIfOpen(ref, store);
        }
    }

    private void closeIfOpen(Ref<EntityStore> ref, Store<EntityStore> store) {
        if (!ref.isValid()) return;
        var player = store.getComponent(ref, Player.getComponentType());
        if (player != null && player.getPageManager().getCustomPage() == this)
            player.getPageManager().setPage(ref, store, Page.None);
    }
}
