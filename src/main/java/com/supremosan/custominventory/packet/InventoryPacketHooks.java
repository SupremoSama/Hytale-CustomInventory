package com.supremosan.custominventory.packet;

import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.protocol.Packet;
import com.hypixel.hytale.protocol.ToServerPacket;
import com.hypixel.hytale.protocol.packets.interface_.CustomPageEvent;
import com.hypixel.hytale.protocol.packets.inventory.DropItemStack;
import com.hypixel.hytale.protocol.packets.inventory.SmartMoveItemStack;
import com.hypixel.hytale.server.core.io.PacketHandler;
import com.hypixel.hytale.server.core.io.ServerManager;
import com.hypixel.hytale.server.core.io.handlers.GenericPacketHandler;
import com.hypixel.hytale.server.core.io.handlers.IPacketHandler;
import com.hypixel.hytale.server.core.io.handlers.SubPacketHandler;
import com.hypixel.hytale.server.core.io.handlers.game.GamePacketHandler;
import com.hypixel.hytale.server.core.io.handlers.game.InventoryPacketHandler;
import com.hypixel.hytale.server.core.universe.PlayerRef;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

final class InventoryPacketHooks implements SubPacketHandler {
    private static final HytaleLogger LOGGER = HytaleLogger.forEnclosingClass();
    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    private static final AtomicBoolean FAILURE_LOGGED = new AtomicBoolean();

    private static volatile BiPredicate<PlayerRef, Packet> route;
    private static final AtomicBoolean DISPLACED_LOGGED = new AtomicBoolean();

    private static final Map<PacketHandler, Map<Integer, Consumer<ToServerPacket>>> HOOKED =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Field HANDLERS = handlersField();

    private final IPacketHandler packetHandler;

    private InventoryPacketHooks(IPacketHandler packetHandler) { this.packetHandler = packetHandler; }

    static void install(BiPredicate<PlayerRef, Packet> packetRoute) {
        route = packetRoute;
        if (INSTALLED.compareAndSet(false, true)) ServerManager.get().registerSubPacketHandlers(InventoryPacketHooks::new);
    }

    static void uninstall(BiPredicate<PlayerRef, Packet> packetRoute) {
        if (route == packetRoute) route = null;
    }

    static boolean isHooked(PacketHandler handler) {
        if (handler == null) return false;
        var wrappers = HOOKED.get(handler);
        if (wrappers == null) return false;
        if (HANDLERS == null || !(handler instanceof GamePacketHandler game)) return true;
        boolean intact = true;
        synchronized (wrappers) {
            for (var entry : Map.copyOf(wrappers).entrySet()) {
                var current = current(game, entry.getKey());
                if (current == null || current == entry.getValue()) continue;
                intact = false;
                if (DISPLACED_LOGGED.compareAndSet(false, true)) {
                    LOGGER.atWarning().log("CustomInventory packet hook %d was replaced by %s; chaining it",
                            entry.getKey(), current.getClass().getName());
                }
                hook(game, entry.getKey(), current, wrappers);
            }
        }
        return intact;
    }

    static boolean isHookedPacket(Packet packet) {
        return packet instanceof CustomPageEvent || packet instanceof DropItemStack
                || packet instanceof SmartMoveItemStack;
    }

    @Override
    public void registerHandlers() {
        if (!(packetHandler instanceof GamePacketHandler game)) return;
        var wrappers = new HashMap<Integer, Consumer<ToServerPacket>>();
        hook(game, CustomPageEvent.PACKET_ID, previous(game, CustomPageEvent.PACKET_ID, packet -> game.handle((CustomPageEvent) packet)), wrappers);
        var inventory = game.getSubPacketHandler(InventoryPacketHandler.class);
        if (inventory != null) hook(game, DropItemStack.PACKET_ID, previous(game, DropItemStack.PACKET_ID, packet -> inventory.handle((DropItemStack) packet)), wrappers);
        if (inventory != null) hook(game, SmartMoveItemStack.PACKET_ID, previous(game, SmartMoveItemStack.PACKET_ID, packet -> inventory.handle((SmartMoveItemStack) packet)), wrappers);
        HOOKED.put(game, wrappers);
    }

    private static Consumer<ToServerPacket> previous(GamePacketHandler game, int packetId, Consumer<ToServerPacket> nativeHandler) {
        var current = current(game, packetId);
        return current != null && !isGameLambda(current) ? current : nativeHandler;
    }

    private static boolean isGameLambda(Consumer<ToServerPacket> handler) {
        return handler.getClass().getName().startsWith("com.hypixel.hytale.");
    }

    private static void hook(GamePacketHandler game, int packetId, Consumer<ToServerPacket> fallback,
                             Map<Integer, Consumer<ToServerPacket>> wrappers) {
        Consumer<ToServerPacket> wrapper = packet -> {
            if (!routed(game.getPlayerRef(), packet)) fallback.accept(packet);
        };
        game.registerHandler(packetId, wrapper);
        wrappers.put(packetId, wrapper);
    }

    @SuppressWarnings("unchecked")
    private static Consumer<ToServerPacket> current(GamePacketHandler game, int packetId) {
        if (HANDLERS == null) return null;
        try {
            var handlers = (Consumer<ToServerPacket>[]) HANDLERS.get(game);
            return handlers != null && packetId >= 0 && packetId < handlers.length ? handlers[packetId] : null;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return null;
        }
    }

    private static Field handlersField() {
        try {
            var field = GenericPacketHandler.class.getDeclaredField("handlers");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            LOGGER.atWarning().withCause(failure).log("CustomInventory cannot inspect packet handlers; other mods' handlers may be bypassed");
            return null;
        }
    }

    private static boolean routed(PlayerRef playerRef, ToServerPacket packet) {
        var current = route;
        if (current == null || playerRef == null) return false;
        try {
            return current.test(playerRef, packet);
        } catch (RuntimeException failure) {
            if (FAILURE_LOGGED.compareAndSet(false, true)) {
                LOGGER.atWarning().withCause(failure).log("CustomInventory packet route failed; using the native handler");
            }
            return false;
        }
    }
}
