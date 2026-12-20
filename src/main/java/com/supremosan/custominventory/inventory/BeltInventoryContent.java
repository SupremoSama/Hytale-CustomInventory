package com.supremosan.custominventory.inventory;

import com.hypixel.hytale.server.core.inventory.InventoryComponent;
import com.hypixel.hytale.server.core.inventory.InventoryUtils;
import com.hypixel.hytale.server.core.inventory.container.SortType;
import com.hypixel.hytale.server.core.modules.entity.player.PlayerSettings;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.supremosan.custominventory.api.EquipmentManager;
import com.supremosan.custominventory.api.ExtraEquipment;
import com.supremosan.custominventory.api.InventoryContent;
import com.supremosan.custominventory.api.InventoryContentEvent;
import com.supremosan.custominventory.api.InventoryContext;
import com.supremosan.custominventory.api.InventoryEventBindings;

/**
 * The tool belt page. Its grid is the belt section of {@link NativeInventoryContent}, which the shell mounts into it.
 * The header carries the backpack's buttons (and keys), acting on the belt; the belt's own slot filters still decide
 * what may hang on it.
 */
public final class BeltInventoryContent implements InventoryContent {
    @Override public void build(InventoryContext context, UICommandBuilder commands, InventoryEventBindings bindings, String selector) {
        commands.append(selector, "Inventory/Belt.ui");
    }

    @Override public void handleEvent(InventoryContext context, InventoryContentEvent event) {
        if (InventoryOperations.locked(context.ref(), context.store())) return;
        // The belt is a mod container, not a game section, so the section-id helpers can't find it.
        var belt = InventoryOperations.resolveContainer(context.ref(), context.store(), NativeInventorySection.BELT);
        if (belt == null || belt.getCapacity() == 0) return;
        switch (event.action() == null ? "" : event.action()) {
            case "TakeAll" -> {
                var settings = context.store().getComponent(context.ref(), PlayerSettings.getComponentType());
                InventoryUtils.takeAllWithPriority(context.ref(), belt,
                        settings == null ? PlayerSettings.defaults() : settings, context.store());
            }
            case "PutAll" -> {
                var storage = context.store().getComponent(context.ref(), InventoryComponent.Storage.getComponentType());
                if (storage != null) storage.getInventory().moveAllItemStacksTo(belt);
            }
            case "QuickStack" -> InventoryComponent.getCombined(context.store(), context.ref(), InventoryComponent.HOTBAR_FIRST)
                    .quickStackTo(belt);
            case "SortBackpack" -> belt.sortItems(SortType.TYPE);
            case "BeltSettings" -> {
                EquipmentManager.openSettings(context.ref(), context.store(), ExtraEquipment.BELT);
                return;
            }
            default -> { return; }
        }
        context.requestRefresh();
    }
}
