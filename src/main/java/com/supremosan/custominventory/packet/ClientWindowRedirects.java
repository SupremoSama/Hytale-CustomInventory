package com.supremosan.custominventory.packet;

import com.google.gson.JsonObject;
import com.hypixel.hytale.builtin.adventure.memories.window.MemoriesWindow;
import com.hypixel.hytale.builtin.crafting.window.FieldCraftingWindow;
import com.hypixel.hytale.component.ComponentAccessor;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.protocol.packets.window.WindowAction;
import com.hypixel.hytale.protocol.packets.window.WindowType;
import com.hypixel.hytale.server.core.entity.entities.player.windows.Window;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Takes over the windows that the client requests by itself. The inventory key makes the client open its own
 * inventory and request {@link WindowType#PocketCrafting}; the server then creates the window registered here.
 * The server calls these windows on the world thread, after its own inventory access check.
 */
final class ClientWindowRedirects implements AutoCloseable {
    interface Host {
        /** @return false to open the vanilla window instead. */
        boolean toggleInventory(Ref<EntityStore> ref, Store<EntityStore> store);

        /** The client shows its own inventory again: forget the custom one without sending packets. */
        void relinquishInventory(Ref<EntityStore> ref, Store<EntityStore> store);
    }

    private final Entry pocketCrafting;
    private final Entry memories;

    /** Call from the plugin's start: the builtin plugins register their windows during setup. */
    ClientWindowRedirects(Host host) {
        Objects.requireNonNull(host);
        pocketCrafting = Entry.install(WindowType.PocketCrafting, () -> new PocketCraftingRedirect(host));
        memories = Entry.install(WindowType.Memories, () -> new MemoriesRedirect(host));
    }

    @Override
    public void close() {
        pocketCrafting.restore();
        memories.restore();
    }

    private record Entry(WindowType type, Supplier<? extends Window> installed, Supplier<? extends Window> previous) {
        static Entry install(WindowType type, Supplier<? extends Window> supplier) {
            return new Entry(type, supplier, Window.CLIENT_REQUESTABLE_WINDOW_TYPES.put(type, supplier));
        }

        /** Leaves the entry alone when another plugin has replaced it since. */
        void restore() {
            if (previous == null) Window.CLIENT_REQUESTABLE_WINDOW_TYPES.remove(type, installed);
            else Window.CLIENT_REQUESTABLE_WINDOW_TYPES.replace(type, installed, previous);
        }
    }

    private static final class PocketCraftingRedirect extends Window {
        private final Host host;
        private final JsonObject noData = new JsonObject();
        // Created only when needed: its constructor collects every pocket recipe.
        private FieldCraftingWindow vanilla;

        private PocketCraftingRedirect(Host host) {
            super(WindowType.PocketCrafting);
            this.host = host;
        }

        @Override
        public JsonObject getData() { return vanilla == null ? noData : vanilla.getData(); }

        @Override
        protected boolean onOpen0(Ref<EntityStore> ref, Store<EntityStore> store) {
            // True keeps this window registered until the client closes it, which it does as soon as the custom page
            // replaces its inventory. The server throws when the client closes a window that is not registered.
            if (host.toggleInventory(ref, store)) return true;
            host.relinquishInventory(ref, store);
            vanilla = new FieldCraftingWindow();
            if (!vanilla.onOpen0(ref, store)) return false;
            invalidate();
            return true;
        }

        @Override
        protected void onClose0(Ref<EntityStore> ref, ComponentAccessor<EntityStore> componentAccessor) {
            if (vanilla != null) vanilla.onClose0(ref, componentAccessor);
        }

        @Override
        public void handleAction(Ref<EntityStore> ref, Store<EntityStore> store, WindowAction action) {
            if (vanilla != null) vanilla.handleAction(ref, store, action);
        }
    }

    private static final class MemoriesRedirect extends MemoriesWindow {
        private final Host host;

        private MemoriesRedirect(Host host) { this.host = host; }

        @Override
        public boolean onOpen0(Ref<EntityStore> ref, Store<EntityStore> store) {
            host.relinquishInventory(ref, store);
            return super.onOpen0(ref, store);
        }
    }
}
