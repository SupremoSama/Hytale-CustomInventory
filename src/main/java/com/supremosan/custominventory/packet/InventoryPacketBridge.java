package com.supremosan.custominventory.packet;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.protocol.GameMode;
import com.hypixel.hytale.protocol.Packet;
import com.hypixel.hytale.protocol.packets.interface_.Page;
import com.hypixel.hytale.protocol.packets.interface_.CustomPageEvent;
import com.hypixel.hytale.protocol.packets.interface_.CustomPageEventType;
import com.hypixel.hytale.protocol.packets.inventory.DropItemStack;
import com.hypixel.hytale.protocol.packets.inventory.SmartMoveItemStack;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.io.adapter.PacketAdapters;
import com.hypixel.hytale.server.core.io.adapter.PacketFilter;
import com.hypixel.hytale.server.core.io.adapter.PlayerPacketWatcher;
import com.hypixel.hytale.server.core.io.handlers.game.GamePacketHandler;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.supremosan.custominventory.ui.InventoryShellPage;
import com.supremosan.custominventory.ui.TooltipSweepPage;

import java.util.Objects;
import java.util.function.BiPredicate;

public final class InventoryPacketBridge implements AutoCloseable {
    @FunctionalInterface
    public interface InventoryOpener {
        void open(Ref<EntityStore> ref, Store<EntityStore> store, PlayerRef playerRef);
    }

    private static final HytaleLogger LOGGER = HytaleLogger.forEnclosingClass();
    private final InventoryOpener opener;
    private final InventoryPacketRouter<PlayerRef> router;
    private final BiPredicate<PlayerRef, Packet> packetRoute = this::route;
    private PacketFilter inboundRegistration;
    private PacketFilter outboundRegistration;
    private ClientWindowRedirects windowRedirects;
    private volatile boolean registered;
    private volatile boolean closed;
    public InventoryPacketBridge(InventoryOpener opener) {
        this.opener = Objects.requireNonNull(opener);
        router = new InventoryPacketRouter<>(new InventoryPacketRouter.Actions<>() {
            @Override
            public boolean enqueue(PlayerRef playerRef, Runnable task) {
                return enqueueOnWorld(playerRef, task);
            }

            @Override
            public void closeInventory(PlayerRef playerRef) {
                var context = currentContext(playerRef);
                var page = ownedPage(context);
                if (page != null && (!page.isHostedView() || context.player().getGameMode() == GameMode.Adventure)) closePage(context);
            }

            @Override
            public void dropHoveredInventoryItem(PlayerRef playerRef, DropItemStack dropPacket) {
                var context = currentContext(playerRef);
                var page = ownedPage(context);
                if (page != null) page.dropHoveredItem(context.ref(), context.store(), dropPacket);
            }

            @Override
            public void smartMoveInventoryItem(PlayerRef playerRef, SmartMoveItemStack smartPacket) {
                var context = currentContext(playerRef);
                var page = ownedPage(context);
                if (page != null) page.smartMoveItem(context.ref(), context.store(), smartPacket);
            }

            @Override
            public void handleCustomPageInput(PlayerRef playerRef, CustomPageEvent event) {
                var context = currentContext(playerRef);
                var page = ownedPage(context);
                if (context == null) return;
                if (event.type == CustomPageEventType.Data && page != null && router.canDispatchInventoryInput(playerRef)
                        && page.tryHandleInventoryInput(context.ref(), context.store(), event.data)) return;
                // The client closes the page itself on Esc, and the tooltip of the item under the mouse stays.
                boolean sweepTooltip = event.type == CustomPageEventType.Dismiss
                        && context.player().getPageManager().getCustomPage() instanceof InventoryShellPage shell
                        && shell.belongsTo(playerRef) && shell.leavesTooltipOnDismiss();
                context.player().getPageManager().handleLegacyCustomPageEvent(context.ref(), context.store(), event);
                if (sweepTooltip) TooltipSweepPage.open(context.ref(), context.store(), playerRef);
            }
        }, InventoryShellPage.class.getName());
    }

    public synchronized void register() {
        if (closed) throw new IllegalStateException("Inventory packet bridge is closed");
        if (registered) return;
        registered = true;
        outboundRegistration = PacketAdapters.registerOutbound((PlayerPacketWatcher) router::observeServerPacket);

        InventoryPacketHooks.install(packetRoute);

        inboundRegistration = (handler, packet) -> InventoryPacketHooks.isHookedPacket(packet)
                && handler instanceof GamePacketHandler game && !InventoryPacketHooks.isHooked(game)
                && route(game.getPlayerRef(), packet);
        PacketAdapters.registerInbound(inboundRegistration);

        windowRedirects = new ClientWindowRedirects(new ClientWindowRedirects.Host() {
            @Override
            public boolean toggleInventory(Ref<EntityStore> ref, Store<EntityStore> store) {
                return InventoryPacketBridge.this.toggleInventory(context(ref, store));
            }

            @Override
            public void relinquishInventory(Ref<EntityStore> ref, Store<EntityStore> store) {
                var context = context(ref, store);
                if (ownedPage(context) == null) return;
                router.relinquish(context.playerRef());
                context.player().getPageManager().resetPages(context.playerRef());
            }
        });
    }

    public boolean usesTransportHooks(PlayerRef playerRef) {
        return InventoryPacketHooks.isHooked(playerRef.getPacketHandler());
    }

    private boolean route(PlayerRef playerRef, Packet packet) {
        if (playerRef == null || !registered || closed) return false;
        return router.route(playerRef, packet);
    }

    public synchronized void unregister() {
        if (closed) return;
        registered = false;
        closed = true;
        if (windowRedirects != null) {
            windowRedirects.close();
            windowRedirects = null;
        }
        InventoryPacketHooks.uninstall(packetRoute);
        router.close();
        try {
            if (inboundRegistration != null) {
                PacketAdapters.deregisterInbound(inboundRegistration);
                inboundRegistration = null;
            }
        } finally {
            if (outboundRegistration != null) {
                PacketAdapters.deregisterOutbound(outboundRegistration);
                outboundRegistration = null;
            }
        }
    }

    public void disconnect(PlayerRef playerRef) { router.disconnect(playerRef); }

    public void synchronizeGameMode(PlayerRef playerRef) {
        enqueueOnWorld(playerRef, () -> {
            var context = currentContext(playerRef);
            if (context != null) router.observeGameMode(playerRef, context.player().getGameMode());
        });
    }

    public void worldRemoval(PlayerRef playerRef) { router.worldRemoval(playerRef); }

    public int trackedConnections() { return router.trackedConnections(); }

    @Override
    public void close() { unregister(); }

    private boolean enqueueOnWorld(PlayerRef playerRef, Runnable task) {
        if (!registered || closed) return false;
        var ref = playerRef.getReference();
        if (ref == null || !ref.isValid()) return false;
        var store = ref.getStore();
        var world = store.getExternalData().getWorld();
        try {
            world.execute(() -> {
                if (!registered || closed || playerRef.getReference() != ref || !ref.isValid()
                        || ref.getStore() != store) return;
                task.run();
            });
            return true;
        } catch (RuntimeException worldStopped) {
            return false;
        }
    }

    private static Context currentContext(PlayerRef playerRef) {
        var ref = playerRef.getReference();
        if (ref == null || !ref.isValid()) return null;
        var store = ref.getStore();

        return store.getExternalData().getWorld().isInThread() ? context(ref, store) : null;
    }

    /** World thread only. */
    private static Context context(Ref<EntityStore> ref, Store<EntityStore> store) {
        var playerRef = store.getComponent(ref, PlayerRef.getComponentType());
        var player = store.getComponent(ref, Player.getComponentType());
        return playerRef == null || player == null ? null : new Context(ref, store, playerRef, player);
    }

    private static void closePage(Context context) {
        var page = ownedPage(context);
        if (page != null) {
            page.close(context.ref(), context.store());
            return;
        }
        context.player().getPageManager().setPage(context.ref(), context.store(), Page.None);
    }

    private static InventoryShellPage ownedPage(Context context) {
        if (context == null) return null;
        var current = context.player().getPageManager().getCustomPage();
        return current instanceof InventoryShellPage shell && shell.belongsTo(context.playerRef())
                && shell.canRefocus(context.ref(), context.store()) ? shell : null;
    }

    /** Inventory key. Returns false when the vanilla inventory should open instead. World thread only. */
    private boolean toggleInventory(Context context) {
        if (!registered || closed || context == null || context.player().getGameMode() != GameMode.Adventure) return false;
        if (ownedPage(context) != null) {
            closePage(context);
            return true;
        }
        try {
            opener.open(context.ref(), context.store(), context.playerRef());
            return ownedPage(context) != null;
        } catch (RuntimeException failure) {
            LOGGER.atWarning().withCause(failure).log("Unable to open CustomInventory for %s", context.playerRef().getUuid());
            closePage(context);
            return true;
        }
    }

    private record Context(Ref<EntityStore> ref, Store<EntityStore> store, PlayerRef playerRef, Player player) { }
}
