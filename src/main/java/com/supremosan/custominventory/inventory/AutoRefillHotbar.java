package com.supremosan.custominventory.inventory;

import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.modules.entity.player.PlayerSettings;
import com.supremosan.custominventory.api.InventoryContext;

import java.util.Objects;

public final class AutoRefillHotbar {
    private AutoRefillHotbar() { }

    public static boolean enabled(InventoryContext context) {
        var settings = context.store().getComponent(context.ref(), PlayerSettings.getComponentType());
        return (settings == null ? PlayerSettings.defaults() : settings).autoRefillHotbar();
    }

    public static void toggle(InventoryContext context) {
        var settings = context.store().getComponent(context.ref(), PlayerSettings.getComponentType());
        if (settings == null) settings = PlayerSettings.defaults();
        context.store().putComponent(context.ref(), PlayerSettings.getComponentType(), toggled(settings));
    }

    public static Message tooltip(boolean enabled) {
        return Message.translation("server.custominventory.tooltip.auto_refill_hotbar")
                .param("enabled", Boolean.toString(enabled));
    }

    static PlayerSettings toggled(PlayerSettings settings) {
        Objects.requireNonNull(settings);
        return new PlayerSettings(
                settings.showEntityMarkers(),
                settings.armorItemsPreferredPickupLocation(),
                settings.weaponAndToolItemsPreferredPickupLocation(),
                settings.usableItemsItemsPreferredPickupLocation(),
                settings.solidBlockItemsPreferredPickupLocation(),
                settings.miscItemsPreferredPickupLocation(),
                settings.creativeSettings(),
                settings.hideHelmet(),
                settings.hideCuirass(),
                settings.hideGauntlets(),
                settings.hidePants(),
                settings.voiceSettings(),
                !settings.autoRefillHotbar());
    }
}
