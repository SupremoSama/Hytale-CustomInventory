package com.supremosan.custominventory.ui;

import com.hypixel.hytale.server.core.universe.PlayerRef;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * Keeps 3D previews (character, item) off a newly opened inventory for a moment.
 *
 * <p>Since game update 8, the client can crash with "Incomplete framebuffer Preview:
 * FRAMEBUFFER_INCOMPLETE_ATTACHMENT" when a custom page that already contains a preview
 * component is the first custom UI opened. Adding the previews about 200 ms after the
 * page opens avoids it.</p>
 */
public final class PreviewWarmup {
    public static final long DELAY_MILLIS = 200;

    private static final Map<PlayerRef, Gate> GATES = new WeakHashMap<>();

    private record Gate(long token, boolean ready) { }

    private static long nextToken;

    private PreviewWarmup() { }

    /** Closes the gate for a page that is opening, and returns the token that may reopen it. */
    public static synchronized long hold(PlayerRef player) {
        long token = ++nextToken;
        GATES.put(player, new Gate(token, false));
        return token;
    }

    /** Opens the gate, unless a newer page has closed it since. Returns whether it opened. */
    public static synchronized boolean release(PlayerRef player, long token) {
        var gate = GATES.get(player);
        if (gate == null || gate.token() != token) return false;
        GATES.put(player, new Gate(token, true));
        return true;
    }

    /** Whether previews may be added to this player's inventory page. */
    public static synchronized boolean ready(PlayerRef player) {
        var gate = GATES.get(player);
        return gate == null || gate.ready();
    }
}
