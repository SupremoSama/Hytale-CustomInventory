package com.supremosan.custominventory.inventory;

import com.hypixel.hytale.server.core.inventory.InventoryComponent;

public enum NativeInventorySection {
    STORAGE(InventoryComponent.STORAGE_SECTION_ID, "StorageGrid"),
    HOTBAR(InventoryComponent.HOTBAR_SECTION_ID, "HotbarGrid"),
    ARMOR(InventoryComponent.ARMOR_SECTION_ID, "ArmorGrid"),
    UTILITY(InventoryComponent.UTILITY_SECTION_ID, "UtilityGrid"),
    BACKPACK(InventoryComponent.BACKPACK_SECTION_ID, "BackpackGrid"),
    EXTRA(com.supremosan.custominventory.api.ExtraEquipment.SECTION_ID, "ExtraEquipmentGrid"),
    /** The equipped belt's tool slots: a container from the belt's mod, shown on the belt page. */
    BELT(com.supremosan.custominventory.api.ExtraEquipment.BELT_SECTION_ID, "BeltGrid");

    private final int id;
    private final String gridId;

    NativeInventorySection(int id, String gridId) {
        this.id = id;
        this.gridId = gridId;
    }

    public int id() { return id; }
    public String gridId() { return gridId; }

    /** Not a section of the player's InventoryComponent: moves and drops go straight to its container. */
    public boolean modContainer() { return this == EXTRA || this == BELT; }

    /** Shown in the page area (#ContentHost) while its page is open, and not mounted otherwise. */
    public boolean pageSection() { return this == BACKPACK || this == BELT; }

    public static NativeInventorySection parse(String name) {
        if (name == null) return null;
        try {
            return valueOf(name);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    public static NativeInventorySection fromId(int id) {
        for (var section : values()) if (section.id == id) return section;
        return null;
    }
}
