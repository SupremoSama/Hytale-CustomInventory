package com.supremosan.custominventory.ui;

import com.hypixel.hytale.codec.Codec;
import com.hypixel.hytale.codec.KeyedCodec;
import com.hypixel.hytale.codec.builder.BuilderCodec;
import com.hypixel.hytale.codec.function.FunctionCodec;
import com.hypixel.hytale.codec.ExtraInfo;
import com.hypixel.hytale.codec.util.RawJsonReader;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.protocol.GameMode;
import com.hypixel.hytale.protocol.packets.interface_.CustomPage;
import com.hypixel.hytale.protocol.packets.interface_.CustomPageLifetime;
import com.hypixel.hytale.protocol.packets.interface_.CustomUIEventBindingType;
import com.hypixel.hytale.protocol.packets.interface_.Page;
import com.hypixel.hytale.protocol.packets.inventory.DropItemStack;
import com.hypixel.hytale.protocol.packets.inventory.SmartMoveItemStack;
import com.hypixel.hytale.builtin.adventure.memories.component.PlayerMemories;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.inventory.ItemStack;
import com.hypixel.hytale.server.core.ui.Anchor;
import com.hypixel.hytale.server.core.ui.ItemGridSlot;
import com.hypixel.hytale.server.core.ui.PatchStyle;
import com.hypixel.hytale.server.core.ui.Value;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.entity.entities.player.pages.InteractiveCustomUIPage;
import com.hypixel.hytale.server.core.ui.builder.EventData;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.ui.builder.UIEventBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.supremosan.custominventory.CustomInventoryPlugin;
import com.supremosan.custominventory.api.*;
import com.supremosan.custominventory.inventory.NativeInventoryContent;
import com.supremosan.custominventory.inventory.NativeInventorySection;
import com.supremosan.custominventory.inventory.InventoryOperations;
import com.supremosan.custominventory.inventory.PocketCraftingContent;
import com.supremosan.custominventory.inventory.CollectedMemoriesContent;
import com.supremosan.custominventory.inventory.BackpackInventoryContent;
import com.supremosan.custominventory.inventory.BeltInventoryContent;
import com.supremosan.custominventory.ui.player.PlayerInventoryPanel;
import com.supremosan.custominventory.ui.player.UtilitySlotSelector;

import java.util.Objects;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class InventoryShellPage extends InteractiveCustomUIPage<InventoryShellPage.Event> {
    private static final HytaleLogger LOGGER = HytaleLogger.forEnclosingClass();
    public static final String DEFAULT_PAGE = "inventory:native";
    public static final String MEMORIES_PAGE = "inventory:memories";
    public static final String BACKPACK_PAGE = "inventory:backpack";
    /** Registered by {@link com.supremosan.custominventory.api.EquipmentManager#setContainerProvider} for the belt. */
    public static final String BELT_PAGE = "inventory:belt";

    private static final String INVENTORY_PANELS = "@inventory:panels";
    private static final String PLAYER_PANEL = "@inventory:player";
    private static final int MAX_VISIBLE_BACKPACK_SLOTS = 45;

    // The client sends no key presses from an open page, except the KeyDown event of a focused text field.
    private static final String KEY_FIELD_HOST = "#KeyCatcherHost";
    private static final String KEY_FIELD = "KeyField";
    private static final int LEFT_SHIFT = 0x400000E1;
    private static final int RIGHT_SHIFT = 0x400000E5;
    private static final long KEY_FIELD_REFOCUS_MILLIS = 150;
    private boolean searchFocused;
    private boolean carrying;
    private long lastQuickMoveNanos;
    private int keyFieldMount;
    // KeyDown does not tell whether Shift is held, so a drop waits for the letter the press types.
    private static final long DROP_LETTER_WAIT_MILLIS = 100;
    private static final long SHIFT_REPEAT_MILLIS = 600;
    private int dropPresses;
    private boolean dropWaiting;
    private long lastShiftNanos;
    /*
     * A Shift-drag (see NativeInventoryContent) ends when Shift is let go. The client reports no release of the mouse
     * button, but while Shift is held the focused key field gets a KeyDown repeat every few dozen milliseconds.
     */
    private static final long SHIFT_REPEAT_GAP_MILLIS = 150;
    private static final long SHIFT_FIRST_REPEAT_MILLIS = 1050; // Windows' longest repeat delay is one second
    private static final long SWEEP_FOCUS_GRACE_MILLIS = 200;
    private static final long SWEEP_CHECK_MILLIS = 50;
    private long shiftKeyNanos;
    private boolean shiftKeyRepeat;
    private long shiftRepeatNanos;
    private long keyFieldMountNanos;
    private long sweepStartNanos;
    private int sweepWatch;
    // The client keeps an item tooltip on screen when the server closes the page while the mouse is on the item.
    private static final long CLOSE_DELAY_MILLIS = 50;
    private boolean closing;
    private final NativeInventoryContent inventoryPanels;
    private final PlayerInventoryPanel playerPanel = new PlayerInventoryPanel();
    private final InventoryRegistry registry;
    private final InventoryPageDefinition hostedView;
    private final InventoryUiExtension viewExtension;
    private final Map<String, MountedExtension> extensions = new LinkedHashMap<>();
    private long extensionSequence;
    private boolean opened;
    private boolean viewExtensionMounted;
    private String navigationInstanceId;
    private java.util.List<InventoryPageDefinition> renderedPages = java.util.List.of();
    private java.util.List<InventoryButtonDefinition> renderedButtons = java.util.List.of();
    private record MountedExtension(InventoryRegistry.Entry<InventoryUiExtensionDefinition> registration,
                                    InventoryUiExtension extension, InventoryContext context, String token) {}
    private final Consumer<InventoryShellPage> dismissedCallback;
    private final AtomicBoolean refreshQueued = new AtomicBoolean();
    private final AtomicBoolean panelRefreshQueued = new AtomicBoolean();
    /** Whether CharacterPreview.ui is on the page; see PreviewWarmup. */
    private boolean characterPreviewAttached;
    private ScheduledFuture<?> panelRefresh;
    private InventoryPageDefinition activeDefinition;
    private InventoryRegistry.Entry<InventoryPageDefinition> activeRegistration;
    private final Map<String, InventoryRegistry.Entry<InventoryButtonDefinition>> mountedButtons = new HashMap<>();
    private final Map<String, InventoryRegistry.Entry<InventoryPageDefinition>> mountedPages = new HashMap<>();
    private String pageInstanceId = UUID.randomUUID().toString();
    private InventoryContent activeContent;
    private volatile InventoryContext activeContext;
    private String pageId = DEFAULT_PAGE;
    /** The page each player last had selected, so the inventory reopens on it. */
    private static final Map<UUID, String> LAST_PAGE = new java.util.concurrent.ConcurrentHashMap<>();
    private String sessionId;

    private String contentSessionId;
    private long revision;
    private volatile boolean dismissed;
    private NativeTabState nativeTabState;
    private String memoriesTabSelector;
    private String backpackTabSelector;

    public InventoryShellPage(PlayerRef playerRef, InventoryRegistry registry,
                              Consumer<InventoryShellPage> dismissedCallback) {
        this(playerRef, registry, dismissedCallback, null, null);
    }

    public InventoryShellPage(PlayerRef playerRef, InventoryRegistry registry,
                              Consumer<InventoryShellPage> dismissedCallback,
                              InventoryPageDefinition hostedView, InventoryUiExtension viewExtension) {
        super(playerRef, CustomPageLifetime.CanDismissOrCloseThroughInteraction, Event.CODEC);
        this.registry = Objects.requireNonNull(registry);
        this.inventoryPanels = new NativeInventoryContent(this.registry);
        this.dismissedCallback = Objects.requireNonNull(dismissedCallback);
        this.hostedView = hostedView;
        this.viewExtension = viewExtension;
        if (hostedView != null) pageId = hostedView.id();
        else pageId = LAST_PAGE.getOrDefault(playerRef.getUuid(), DEFAULT_PAGE);
    }

    public static void forget(UUID player) {
        LAST_PAGE.remove(player);
    }

    @Override
    public void build(Ref<EntityStore> ref, UICommandBuilder commands,
                      UIEventBuilder events, Store<EntityStore> store) {
        activeContext = createContext(ref, store);
        long previewToken = PreviewWarmup.hold(playerRef);
        render(commands, events, true);
        startPanelRefresh();
        releasePreviews(previewToken);
    }

    private void releasePreviews(long token) {
        Runnable release = () -> {
            if (!dismissed && PreviewWarmup.release(playerRef, token)) requestRefresh();
        };
        try {
            CustomInventoryPlugin.get().getTaskRegistry().schedule(release, PreviewWarmup.DELAY_MILLIS, TimeUnit.MILLISECONDS);
        } catch (IllegalStateException | RejectedExecutionException pluginStopped) {
            PreviewWarmup.release(playerRef, token);
        }
    }

    /** Whether the client closing the page now (Esc) would leave the tooltip of the item under the mouse on screen. */
    public boolean leavesTooltipOnDismiss() {
        return !closing && !dismissed && !inventoryPanels.isDragging() && inventoryPanels.isPointerOnItem();
    }

    /** Closes the page after taking down the item tooltip, which needs a moment on the client. World thread only. */
    public void close(Ref<EntityStore> ref, Store<EntityStore> store) {
        if (closing || dismissed || !isActive(ref, store)) return;
        var commands = new UICommandBuilder();
        if (!inventoryPanels.isDragging() && !inventoryPanels.hidePointedItem(commands, "#InventoryShell")
                && activeContent instanceof PocketCraftingContent crafting) crafting.hideItems(commands, "#ContentHost");
        if (commands.getCommands().length == 0) {
            closeNow(ref, store);
            return;
        }
        closing = true;
        sendPresentationUpdate(ref, store, commands);
        try {
            CustomInventoryPlugin.get().getTaskRegistry().schedule(
                    () -> runOnWorld(store.getExternalData().getWorld(), () -> closeNow(ref, store)),
                    CLOSE_DELAY_MILLIS, TimeUnit.MILLISECONDS);
        } catch (IllegalStateException | RejectedExecutionException pluginStopped) {
            closeNow(ref, store);
        }
    }

    private void closeNow(Ref<EntityStore> ref, Store<EntityStore> store) {
        if (dismissed || !isActive(ref, store)) return;
        store.getComponent(ref, Player.getComponentType()).getPageManager().setPage(ref, store, Page.None);
    }

    public void refocus(Ref<EntityStore> ref, Store<EntityStore> store) {
        if (closing || !canRefocus(ref, store) || !remainInAdventure(ref, store)) return;
        activeContext = createContext(ref, store);
        var commands = new UICommandBuilder();
        var events = new UIEventBuilder();
        try {
            render(commands, events, true);
            var player = store.getComponent(ref, Player.getComponentType());
            if (player != null && isActive(ref, store)) {
                player.getPageManager().updateLegacyCustomPage(new CustomPage(getClass().getName(),
                        true, true, getLifetime(), commands.getCommands(), events.getEvents()));
            }
        } catch (RuntimeException failure) {
            if (isActive(ref, store)) {
                store.getComponent(ref, Player.getComponentType()).getPageManager().setPage(ref, store, Page.None);
            } else onDismiss(ref, store);
            throw failure;
        }
    }

    private void render(UICommandBuilder commands, UIEventBuilder events, boolean initial) {
        var pages = hostedView == null ? registry.pagesSnapshot() : java.util.List.<InventoryPageDefinition>of();
        if ((MEMORIES_PAGE.equals(pageId) && memoryCapacity(activeContext) == 0)
                || (BACKPACK_PAGE.equals(pageId) && backpackCapacity(activeContext) == 0)
                || (BELT_PAGE.equals(pageId) && beltCapacity(activeContext) == 0)) pageId = DEFAULT_PAGE;
        var selectedRegistration = hostedView == null ? registry.getPageRegistration(pageId) : null;
        if (selectedRegistration == null && !pages.isEmpty()) selectedRegistration = registry.getPageRegistration(pages.getFirst().id());
        var selected = hostedView != null ? hostedView : selectedRegistration == null ? null : selectedRegistration.definition();
        boolean pageChanged = selectedRegistration != activeRegistration || selected != activeDefinition;
        if (pageChanged) {
            searchFocused = false;
            dismissContent();
            activeRegistration = selectedRegistration;
            activeDefinition = selected;
            pageId = selected == null ? null : selected.id();
            activeContext = createContext(activeContext.ref(), activeContext.store());
            activeContent = selected == null ? null : Objects.requireNonNull(selected.factory().apply(activeContext),
                    "Inventory page factory returned null: " + selected.id());
        }
        pageId = selected == null ? null : selected.id();
        if (hostedView == null && pageId != null) LAST_PAGE.put(playerRef.getUuid(), pageId);
        boolean keepBackpackBody = !initial && !pageChanged
                && (activeContent instanceof BackpackInventoryContent || activeContent instanceof BeltInventoryContent);
        sessionId = pageInstanceId + ":" + (++revision);
        var buttons = hostedView == null ? registry.buttonsSnapshot() : java.util.List.<InventoryButtonDefinition>of();
        boolean remountNavigation = initial || !pages.equals(renderedPages) || !buttons.equals(renderedButtons)
                || mountedPages.entrySet().stream().anyMatch(e -> registry.getPageRegistration(e.getKey()) != e.getValue())
                || mountedButtons.entrySet().stream().anyMatch(e -> registry.getButtonRegistration(e.getKey()) != e.getValue());
        if (remountNavigation) navigationInstanceId = UUID.randomUUID().toString();
        renderedPages = pages;
        renderedButtons = buttons;
        mountedButtons.clear();
        mountedPages.clear();

        if (initial) {
            commands.append("Inventory/InventoryShell.ui");
            commands.set("#InventoryBackdrop #InventoryDropZone.Slots", new ItemGridSlot[]{new ItemGridSlot()});
            commands.append("Inventory/Navigation.ui");
            commands.set("#NavigationVersionLabel.Text", GameVersionLabel.text());
            commands.append("Inventory/InputHints.ui");
            commands.append("#PlayerPanelHost", "Inventory/PlayerPanel.ui");
            commands.append("#InventoryPanelHost", "Inventory/InventoryPanel.ui");
            characterPreviewAttached = false;
        } else {
            if (pageChanged) commands.clear("#ContentHost");
            if (hostedView == null && remountNavigation) {
                commands.clear("#Navigation");
                commands.clear("#ExtensionButtons");
            }
        }

        if (!characterPreviewAttached && PreviewWarmup.ready(playerRef)) {
            commands.append("#PlayerPanelHost #CharacterPreviewHost", "Inventory/CharacterPreview.ui");
            characterPreviewAttached = true;
        }

        if (initial) {
            var backdropEvents = new InventoryEventBindings(events, "#InventoryBackdrop", INVENTORY_PANELS, pageInstanceId);
            backdropEvents.bind(CustomUIEventBindingType.Dropped, "#InventoryDropZone", "DropOutside", "", false);
            var hintsEvents = new InventoryEventBindings(events, "#InventoryHelpHints", INVENTORY_PANELS, pageInstanceId);
            hintsEvents.bind(CustomUIEventBindingType.Activating, "#InventoryDropButton", "DropSelected", "", false);
            hintsEvents.bind(CustomUIEventBindingType.Activating, "#InventoryDropButtonActive", "DropSelected", "", false);
            playerPanel.build(activeContext, commands,
                    new InventoryEventBindings(events, "#PlayerPanelHost", PLAYER_PANEL, pageInstanceId),
                    new InventoryEventBindings(events, "#ExtraEquipmentHost", PLAYER_PANEL, pageInstanceId), "#PlayerPanelHost");
            inventoryPanels.build(activeContext, commands,
                    new InventoryEventBindings(events, "#InventoryShell", INVENTORY_PANELS, pageInstanceId), "#InventoryShell");
            events.addEventBinding(CustomUIEventBindingType.Activating, "#CloseButton", persistentCoreEvent("Close"));
            events.addEventBinding(CustomUIEventBindingType.Activating, "#NavigationInventoryButton", persistentCoreEvent("Close"));
            events.addEventBinding(CustomUIEventBindingType.Activating, "#InventoryBackButton", persistentCoreEvent("Close"));
            events.addEventBinding(CustomUIEventBindingType.Activating, "#NavigationMapButton", persistentCoreEvent("Map"));
            events.addEventBinding(CustomUIEventBindingType.Activating, "#NavigationChaptersButton", persistentCoreEvent("Chapters"));
            events.addEventBinding(CustomUIEventBindingType.Activating, "#RefreshButton", persistentCoreEvent("Refresh"));
            mountKeyField(commands, events);
            for (String group : new String[]{KEY_FIELD_HOST, "#InventoryShell"})
                new InventoryEventBindings(events, "", INVENTORY_PANELS, pageInstanceId)
                        .bind(CustomUIEventBindingType.Dismissing, group, "KeyFieldDismissed", "", false);
        } else {
            inventoryPanels.refresh(activeContext, commands, "#InventoryShell");
            playerPanel.refresh(activeContext, commands, "#PlayerPanelHost");
        }
        renderHeader(commands, events, initial || pageChanged, selected);
        commands.set("#NavigationMapButton.Disabled", !activeContext.store().getExternalData().getWorld().getWorldMapManager().isWorldMapEnabled());
        if (!(activeContent instanceof BackpackInventoryContent)) inventoryPanels.unmountBackpack();
        if (!(activeContent instanceof BeltInventoryContent)) inventoryPanels.unmountPageSection(NativeInventorySection.BELT);
        memoriesTabSelector = null;
        backpackTabSelector = null;

        for (int index = 0; index < pages.size(); index++) {
            var definition = pages.get(index);
            var registration = registry.getPageRegistration(definition.id());
            if (registration != null && registration.definition() == definition) mountedPages.put(definition.id(), registration);
            if (remountNavigation) commands.append("#Navigation", "Inventory/NavigationButton.ui");
            String selector = "#Navigation[" + index + "] #EntryButton";
            commands.setObject("#Navigation[" + index + "].Anchor", tabAnchor(index));
            renderTab(commands, selector, definition.id(), definition.title(), definition == selected);
            if (MEMORIES_PAGE.equals(definition.id())) memoriesTabSelector = selector;
            if (BACKPACK_PAGE.equals(definition.id())) backpackTabSelector = selector;
            if (remountNavigation) events.addEventBinding(CustomUIEventBindingType.Activating, selector, navigationEvent("Navigate", definition.id()));
        }
        for (int index = 0; index < buttons.size(); index++) {
            var definition = buttons.get(index);
            var registration = registry.getButtonRegistration(definition.id());
            if (registration != null && registration.definition() == definition) mountedButtons.put(definition.id(), registration);
            if (remountNavigation) commands.append("#ExtensionButtons", "Inventory/NavigationButton.ui");
            String selector = "#ExtensionButtons[" + index + "] #EntryButton";
            commands.setObject("#ExtensionButtons[" + index + "].Anchor", tabAnchor(index + pages.size()));
            renderTab(commands, selector, definition.id(), definition.title(), false);
            if (remountNavigation) events.addEventBinding(CustomUIEventBindingType.Activating, selector, navigationEvent("Button", definition.id()));
        }
        applyCharacterTabLayout(commands, pages.size() + buttons.size());
        nativeTabState = readNativeTabState(activeContext);
        writeNativeBadges(commands, nativeTabState);

        if (activeContent != null && !keepBackpackBody) {
            var bindings = new InventoryEventBindings(events, "#ContentHost", pageId, sessionId);
            if (!initial && !pageChanged) activeContent.refresh(activeContext, commands, bindings, "#ContentHost");
            else activeContent.build(activeContext, commands, bindings, "#ContentHost");

            if (initial || pageChanged || bindings.bindingCount() > 0) contentSessionId = sessionId;
        } else if (activeContent == null) {
            commands.appendInline("#ContentHost", "Label { Text: \"No inventory pages registered.\"; Style: (TextColor: #c9d6df, FontSize: 18); }");
        }
        if (activeContent instanceof BackpackInventoryContent) {
            inventoryPanels.mountBackpack(activeContext, commands,
                    new InventoryEventBindings(events, "#InventoryShell", INVENTORY_PANELS, pageInstanceId), "#InventoryShell", !keepBackpackBody);
            commands.set("#ContentHost #BackpackGrid.ShowScrollbar", backpackCapacity(activeContext) > MAX_VISIBLE_BACKPACK_SLOTS);
        }
        if (activeContent instanceof BeltInventoryContent) {
            inventoryPanels.mountPageSection(NativeInventorySection.BELT, activeContext, commands,
                    new InventoryEventBindings(events, "#InventoryShell", INVENTORY_PANELS, pageInstanceId), "#InventoryShell", !keepBackpackBody);
        }
        renderExtensions(commands, events, initial);
    }

    private void renderExtensions(UICommandBuilder commands, UIEventBuilder events, boolean initial) {
        var snapshot = registry.extensionsSnapshot();
        var iterator = extensions.entrySet().iterator();
        while (iterator.hasNext()) {
            var mounted = iterator.next();
            if (registry.getExtensionRegistration(mounted.getKey()) != mounted.getValue().registration()) {
                iterator.remove();
                InventoryUiEditor.removeContribution(commands, mounted.getValue().token());
                closeExtension(mounted.getValue().extension(), mounted.getValue().context());
            }
        }
        for (var registration : snapshot) {
            String id = registration.definition().id();
            var mounted = extensions.get(id);
            boolean created = mounted == null;
            if (created) {
                String token = "E" + (++extensionSequence);
                var context = extensionContext(registration, token);
                mounted = new MountedExtension(registration, Objects.requireNonNull(registration.definition().factory().apply(context)),
                        context, token);
                extensions.put(id, mounted);
            }
            if (initial || created) InventoryUiEditor.mountContribution(commands, mounted.token());
            try (var editor = new InventoryUiEditor(commands,
                    new InventoryEventBindings(events, "", "@extension:" + id, pageInstanceId), mounted.token())) {
                if (initial || created) mounted.extension().onCreated(mounted.context(), editor);
                mounted.extension().onUpdate(mounted.context(), editor);
            }
            if (!opened || created) mounted.extension().onOpened(mounted.context());
        }
        if (viewExtension != null) {
            viewExtensionMounted = true;
            try (var editor = new InventoryUiEditor(commands,
                    new InventoryEventBindings(events, "", "@extension:view", pageInstanceId))) {
                if (initial) viewExtension.onCreated(activeContext, editor);
                viewExtension.onUpdate(activeContext, editor);
            }
            if (!opened) viewExtension.onOpened(activeContext);
        }
        opened = true;
    }

    private void closeExtension(InventoryUiExtension extension, InventoryContext context) {
        try { extension.onClosed(context); }
        catch (RuntimeException failure) { LOGGER.atWarning().withCause(failure).log("Inventory extension cleanup failed"); }
    }

    private InventoryContext extensionContext(InventoryRegistry.Entry<InventoryUiExtensionDefinition> registration, String token) {
        var context = createContext(activeContext.ref(), activeContext.store(), false);
        java.util.function.BooleanSupplier registered = () -> registry.getExtensionRegistration(registration.definition().id()) == registration;
        return new InventoryContext(context.ref(), context.store(), context.playerRef(),
                () -> { if (registered.getAsBoolean()) context.requestRefresh(); }, context.viewId(),
                () -> { if (registered.getAsBoolean()) context.requestClose(); },
                () -> registered.getAsBoolean() && context.isActive(),
                commands -> {
                    if (!registered.getAsBoolean()) return;
                    for (var command : commands.getCommands()) {
                        if (command.selector == null || java.util.List.of("#ContentExtensions", "#HeaderExtensions", "#NavigationExtensions",
                                "#ButtonExtensions", "#AuxiliaryExtensions").stream()
                                .noneMatch(root -> command.selector.startsWith(root + " #CIContribution" + token + " ")))
                            throw new IllegalArgumentException("Updates must target this registration's contribution elements");
                    }
                    context.update(commands);
                });
    }

    private InventoryContext createContext(Ref<EntityStore> ref, Store<EntityStore> store) {
        return createContext(ref, store, true);
    }

    private InventoryContext createContext(Ref<EntityStore> ref, Store<EntityStore> store, boolean contentScoped) {
        String generation = pageInstanceId;
        var contentRegistration = activeRegistration;
        var contentDefinition = activeDefinition;
        java.util.function.BooleanSupplier active = () -> !dismissed && generation.equals(pageInstanceId)
                && (!contentScoped || activeRegistration == contentRegistration && activeDefinition == contentDefinition)
                && playerRef.getReference() == ref && isActive(ref, store);
        Runnable close = () -> runOnWorld(store.getExternalData().getWorld(), () -> {
            if (active.getAsBoolean()) close(ref, store);
        });
        return new InventoryContext(ref, store, playerRef, this::requestRefresh,
                hostedView == null ? DEFAULT_PAGE : hostedView.id(), close, active,
                commands -> {
                    var world = store.getExternalData().getWorld();
                    if (!world.isInThread()) throw new IllegalStateException("Presentation updates require the player's world thread");
                    if (active.getAsBoolean()) {
                        validatePresentation(commands);
                        sendPresentationUpdate(ref, store, commands);
                    }
                });
    }

    private static void runOnWorld(World world, Runnable task) {
        if (world.isInThread()) task.run();
        else world.execute(task);
    }

    private static void validatePresentation(UICommandBuilder commands) {
        var roots = java.util.List.of("#ContentHost ", "#PageHeaderActions ", "#Navigation ", "#ExtensionButtons ", "#AuxiliaryHost ",
                "#ContentExtensions ", "#HeaderExtensions ", "#NavigationExtensions ", "#ButtonExtensions ", "#AuxiliaryExtensions ");
        for (var command : commands.getCommands()) {
            if (command.selector == null
                    || roots.stream().noneMatch(command.selector::startsWith)
                    || command.selector.endsWith(".InventorySectionId") || command.selector.endsWith(".AreItemsDraggable"))
                throw new IllegalArgumentException("Updates must target owned contribution elements; use lifecycle editors for core controls");
        }
    }

    private void renderHeader(UICommandBuilder commands, UIEventBuilder events, boolean mount, InventoryPageDefinition selected) {
        if (mount) commands.clear("#PageHeaderActions");
        boolean memories = activeContent instanceof CollectedMemoriesContent;
        boolean backpack = activeContent instanceof BackpackInventoryContent;
        boolean crafting = activeContent instanceof PocketCraftingContent;
        boolean belt = activeContent instanceof BeltInventoryContent;
        int capacity = backpack ? backpackCapacity(activeContext) : belt ? beltCapacity(activeContext) : 0;
        applyContentLayout(commands, backpack || belt, memories, capacity);
        // The backpack and the belt show their action buttons where the other pages have a title.
        commands.set("#PageTitle.Text", crafting ? text("title.pocket_crafting")
                : memories ? text("title.memories")
                : backpack || belt ? "" : selected == null ? "" : selected.title());
        if (crafting) {
            var content = (PocketCraftingContent) activeContent;
            if (mount) {
                commands.append("#PageHeaderActions", "Inventory/CraftingHeader.ui");
                commands.set("#CraftingSearch.Value", content.getSearch());
                bindRecipeSearch(events, pageInstanceId);
                bindSearchFocus(events);
                events.addEventBinding(CustomUIEventBindingType.Activating, "#ToggleUnknownRecipes",
                        headerEvent("CraftingHeader", "ToggleUnknownRecipes"));
            }
            applyRecipeVisibility(commands, content.isHideUnknownRecipes());
        } else if (memories) {
            if (mount) commands.append("#PageHeaderActions", "Inventory/Memories/Count.ui");
            commands.set("#MemoryCount.Text", memoryCount(activeContext) + "/" + memoryCapacity(activeContext));
        } else if ((backpack || belt) && mount) {
            commands.append("#PageHeaderActions", "Inventory/BackpackActions.ui");
            String[] ids = {"#TakeAllButton", "#PutAllButton", "#QuickStackButton", "#BackpackSortButton"};
            String[] actions = {"TakeAll", "PutAll", "QuickStack", "SortBackpack"};
            // The keys are fixed in handleKeyField, so this does not show the ones bound in the game settings.
            String[] tooltips = {"backpack_take_all", "backpack_put_all", "backpack_quick_stack", "sort_storage"};
            String[] keys = {"Q", "E", "R", "T"};
            for (int index = 0; index < ids.length; index++) {
                commands.set(ids[index] + ".TooltipText",
                        Message.translation("server.custominventory.tooltip." + tooltips[index]).param("key", keys[index]));
                events.addEventBinding(CustomUIEventBindingType.Activating, ids[index], headerEvent("BackpackHeader", actions[index]));
            }
            if (belt && com.supremosan.custominventory.api.EquipmentManager.hasSettingsAction(
                    com.supremosan.custominventory.api.ExtraEquipment.BELT)) {
                commands.append("#PageHeaderActions", "Inventory/BeltSettingsAction.ui");
                commands.set("#BeltSettingsButton.TooltipText", Message.translation("server.custominventory.tooltip.belt_settings"));
                events.addEventBinding(CustomUIEventBindingType.Activating, "#BeltSettingsButton",
                        headerEvent("BackpackHeader", "BeltSettings"));
            }
        }
    }

    // The tabs follow the armor slots on the left of the character: one tab per 76px slot step, each centred on a slot.
    // The strip's background is drawn for this layout by tools/build_tab_background.py, one texture per tab count.
    private static final int TAB_STRIP_TOP = 50;
    private static final int TAB_STEP = 76;
    private static final int TAB_INSET = 4;
    private static final int TAB_SIZE = 70;
    private static final int TAB_BACKGROUND_MIN = 3;
    private static final int TAB_BACKGROUND_MAX = 8;

    static void applyCharacterTabLayout(UICommandBuilder commands, int entries) {
        int tabs = Math.max(TAB_BACKGROUND_MIN, entries);
        var anchor = new Anchor();
        anchor.setLeft(Value.of(303));
        anchor.setTop(Value.of(TAB_STRIP_TOP));
        anchor.setWidth(Value.of(72));
        anchor.setHeight(Value.of(tabs * TAB_STEP + 2 * TAB_INSET - (TAB_STEP - TAB_SIZE)));
        commands.setObject("#CharacterTabs.Anchor", anchor);
        // Past the last texture drawn, the longest one stretches.
        commands.setObject("#CharacterTabs.Background", new PatchStyle(Value.of(
                "Inventory/Textures/SubMenuBackground" + Math.min(tabs, TAB_BACKGROUND_MAX) + ".png")));
    }

    static void applyContentLayout(UICommandBuilder commands, boolean backpack, boolean memories, int capacity) {
        var anchor = new Anchor();
        int visibleSlots = Math.max(1, Math.min(capacity, MAX_VISIBLE_BACKPACK_SLOTS));
        anchor.setHeight(Value.of(backpack ? 70 + ((visibleSlots + 8) / 9) * 76 : 423));
        commands.setObject("#ContentPanel.Anchor", anchor);
        commands.set("#ContentPanel #Content.Padding", Value.ref("Inventory/InventoryShell.ui",
                memories ? "MemoriesContentPadding" : backpack
                        ? capacity > MAX_VISIBLE_BACKPACK_SLOTS ? "ScrollableBackpackContentPadding" : "BackpackContentPadding"
                        : "CraftingContentPadding"));
        commands.set("#PageTitle.Style", Value.ref("Inventory/InventoryShell.ui",
                memories ? "MemoriesPanelTitleStyle" : "PanelTitleStyle"));
    }

    static void applyRecipeVisibility(UICommandBuilder commands, boolean hideUnknown) {
        commands.set("#ToggleUnknownRecipes.Style", Value.ref("Inventory/CraftingHeader.ui",
                hideUnknown ? "HideUnknownRecipesStyle" : "ShowUnknownRecipesStyle"));
    }

    private EventData headerEvent(String action, String contentAction) {
        return new EventData().append("Action", action).append("ContentAction", contentAction).append("SessionId", pageInstanceId);
    }

    public static void bindRecipeSearch(UIEventBuilder events, String pageInstanceId) {
        events.addEventBinding(CustomUIEventBindingType.ValueChanged, "#CraftingSearch",
                new EventData().append("Action", "CraftingHeader").append("ContentAction", "FilterRecipes")
                        .append("SessionId", pageInstanceId).append(Event.SEARCH_QUERY, "#CraftingSearch.Value"), false);
    }

    private void bindSearchFocus(UIEventBuilder events) {
        var search = new InventoryEventBindings(events, "", INVENTORY_PANELS, pageInstanceId);
        search.bind(CustomUIEventBindingType.FocusGained, "#CraftingSearch", "KeyFieldSearchFocused", "", false);
        search.bind(CustomUIEventBindingType.FocusLost, "#CraftingSearch", "KeyFieldSearchBlurred", "", false);
    }

    private static String tabIconPath(String icon, String state) {
        return "Recipes".equals(icon) ? "Common/RecipesIcon.png" : "Inventory/Textures/" + icon + state + "Icon.png";
    }

    private void renderTab(UICommandBuilder commands, String selector, String id, String title, boolean selected) {
        String icon = DEFAULT_PAGE.equals(id) ? "PocketCrafting" : MEMORIES_PAGE.equals(id) ? "Memories"
                : BACKPACK_PAGE.equals(id) ? "Backpack" : BELT_PAGE.equals(id) ? "Belt" : "Recipes";
        boolean locked = pageLocked(id);
        commands.set(selector + ".TooltipText", DEFAULT_PAGE.equals(id) ? text("tab.pocket_crafting")
                : MEMORIES_PAGE.equals(id) ? text(locked ? "tab.memories_locked" : "tab.memories")
                : BACKPACK_PAGE.equals(id) ? text(locked ? "tab.backpack_locked" : "tab.backpack")
                : BELT_PAGE.equals(id) ? text(locked ? "tab.belt_locked" : "tab.belt") : title);
        commands.setObject(selector + " #IconInactive.Background", new PatchStyle(Value.of(tabIconPath(icon, locked ? "Locked" : ""))));
        commands.setObject(selector + " #IconActive.Background", new PatchStyle(Value.of(tabIconPath(icon, "Active"))));
        int size = "Backpack".equals(icon) ? 50 : 48;
        var iconAnchor = new Anchor();
        iconAnchor.setWidth(Value.of(size)); iconAnchor.setHeight(Value.of(size));
        if ("Memories".equals(icon)) iconAnchor.setTop(Value.of(12));
        commands.setObject(selector + " #IconInactive.Anchor", iconAnchor);
        commands.setObject(selector + " #IconActive.Anchor", iconAnchor);
        commands.set(selector + " #IconInactive.Visible", !selected);
        commands.set(selector + " #IconActive.Visible", selected);
        commands.set(selector + ".Style", Value.ref("Inventory/NavigationButton.ui", selected ? "ActiveStyle" : "DefaultStyle"));
        commands.set(selector + " #ActiveBackground.Visible", false);
        commands.set(selector + " #Lock.Visible", locked);
        commands.set(selector + " #Alert.Visible", locked && MEMORIES_PAGE.equals(id));
    }

    private static Anchor tabAnchor(int index) {
        var anchor = new Anchor();
        anchor.setLeft(Value.of(1)); anchor.setTop(Value.of(TAB_INSET + index * TAB_STEP));
        anchor.setWidth(Value.of(TAB_SIZE)); anchor.setHeight(Value.of(TAB_SIZE));
        return anchor;
    }

    private String text(String key) {
        return InventoryText.get(playerRef.getLanguage(), key);
    }

    /** Locked tabs stay enabled, as in vanilla: they show their tooltip and ignore clicks. */
    private boolean pageLocked(String id) {
        return MEMORIES_PAGE.equals(id) && memoryCapacity(activeContext) == 0
                || BACKPACK_PAGE.equals(id) && backpackCapacity(activeContext) == 0
                || BELT_PAGE.equals(id) && beltCapacity(activeContext) == 0;
    }

    private static int memoryCapacity(InventoryContext context) {
        var memories = context.store().getComponent(context.ref(), PlayerMemories.getComponentType());
        return memories == null ? 0 : memories.getMemoriesCapacity();
    }
    private static int memoryCount(InventoryContext context) {
        var memories = context.store().getComponent(context.ref(), PlayerMemories.getComponentType());
        return memories == null ? 0 : memories.getRecordedMemories().size();
    }
    private static int backpackCapacity(InventoryContext context) {
        var backpack = InventoryOperations.resolveContainer(context.ref(), context.store(), NativeInventorySection.BACKPACK);
        return backpack == null ? 0 : backpack.getCapacity();
    }
    private static int beltCapacity(InventoryContext context) {
        var belt = InventoryOperations.resolveContainer(context.ref(), context.store(), NativeInventorySection.BELT);
        return belt == null ? 0 : belt.getCapacity();
    }
    private static NativeTabState readNativeTabState(InventoryContext context) {
        var backpack = InventoryOperations.resolveContainer(context.ref(), context.store(), NativeInventorySection.BACKPACK);
        return new NativeTabState(memoryCapacity(context), memoryCount(context), backpack == null ? 0 : backpack.getCapacity(),
                InventorySlotUsage.occupiedSlots(backpack), beltCapacity(context));
    }
    private void writeNativeBadges(UICommandBuilder commands, NativeTabState state) {
        if (memoriesTabSelector != null) {
            commands.set(memoriesTabSelector + " #Badge.Visible", state.memoryCount() > 0);
            commands.set(memoriesTabSelector + " #BadgeCount.Text", String.valueOf(state.memoryCount()));
        }
        if (backpackTabSelector != null) {
            commands.set(backpackTabSelector + " #Badge.Visible", state.backpackCount() > 0);
            commands.set(backpackTabSelector + " #BadgeCount.Text", String.valueOf(state.backpackCount()));
        }
    }
    private record NativeTabState(int memoryCapacity, int memoryCount, int backpackCapacity, int backpackCount,
                                  int beltCapacity) { }

    private EventData navigationEvent(String action, String target) {
        return new EventData().append("Action", action).append("Target", target).append("SessionId", navigationInstanceId);
    }

    private EventData persistentCoreEvent(String action) {
        return new EventData().append("Action", action).append("SessionId", pageInstanceId);
    }

    @Override
    public void handleDataEvent(Ref<EntityStore> ref, Store<EntityStore> store, Event event) {
        boolean panelEvent = "Content".equals(event.action)
                && (INVENTORY_PANELS.equals(event.pageId) || PLAYER_PANEL.equals(event.pageId));
        boolean persistentEvent = panelEvent || "Close".equals(event.action) || "Map".equals(event.action)
                || "Chapters".equals(event.action) || "Refresh".equals(event.action)
                || "CraftingHeader".equals(event.action) || "BackpackHeader".equals(event.action)
                || "Content".equals(event.action) && (hostedView != null || event.pageId != null && event.pageId.startsWith("@extension:"));

        String expectedSession = "Navigate".equals(event.action) || "Button".equals(event.action)
                ? navigationInstanceId : persistentEvent ? pageInstanceId : contentSessionId;
        if (hostedView != null && "Content".equals(event.action) && hostedView.id().equals(event.pageId))
            expectedSession = contentSessionId;
        if (dismissed || closing || !acceptsEvent(expectedSession, event.sessionId)
                || !isActive(ref, store) || !remainInAdventure(ref, store)) return;
        switch (event.action == null ? "" : event.action) {
            case "Close" -> store.getComponent(ref, Player.getComponentType()).getPageManager().setPage(ref, store, Page.None);
            case "Map" -> {
                if (store.getExternalData().getWorld().getWorldMapManager().isWorldMapEnabled()) {
                    store.getComponent(ref, Player.getComponentType()).getPageManager().setPage(ref, store, Page.Map);
                }
            }
            case "Chapters" -> store.getComponent(ref, Player.getComponentType()).getPageManager().setPage(ref, store, Page.Chapters);
            case "Refresh" -> requestRefresh();
            case "CraftingHeader", "BackpackHeader" -> {
                if (activeRegistration != registry.getPageRegistration(pageId)) return;
                if (("CraftingHeader".equals(event.action) && activeContent instanceof PocketCraftingContent)
                        || ("BackpackHeader".equals(event.action)
                                && (activeContent instanceof BackpackInventoryContent || activeContent instanceof BeltInventoryContent))) {
                    activeContent.handleEvent(activeContext, event.headerContentEvent());
                    requestRefresh();
                }
            }
            case "Navigate" -> {
                var mounted = mountedPages.get(event.target);
                if (mounted != null && mounted == registry.getPageRegistration(event.target) && !pageLocked(event.target)) {
                    pageId = event.target;
                    requestRefresh();
                }
            }
            case "Button" -> {
                var mounted = mountedButtons.get(event.target);
                if (mounted != null && mounted == registry.getButtonRegistration(event.target)) {
                    mounted.definition().action().accept(activeContext);
                    requestRefresh();
                }
            }
            case "Content" -> {
                var contentEvent = new InventoryContentEvent(event.contentAction, event.payload, event.slotIndex,
                        event.dragData(), event.resolvedMouseButton(),
                        event.formValues(), event.shiftHeld);
                if ("@extension:view".equals(event.pageId) && viewExtension != null) {
                    viewExtension.handleEvent(activeContext, contentEvent);
                    requestRefresh();
                    return;
                }
                if (event.pageId != null && event.pageId.startsWith("@extension:")) {
                    String id = event.pageId.substring("@extension:".length());
                    var mounted = extensions.get(id);
                    if (mounted != null && mounted.registration() == registry.getExtensionRegistration(id)) {
                        mounted.extension().handleEvent(mounted.context(), contentEvent);
                        requestRefresh();
                    }
                    return;
                }
                if (INVENTORY_PANELS.equals(event.pageId)) {
                    if (event.contentAction != null && event.contentAction.startsWith(KEY_FIELD)) {
                        handleKeyField(ref, store, event);
                        return;
                    }
                    boolean utilityHover = "UtilityWheelHover".equals(event.contentAction)
                            || "UtilityWheelUnhover".equals(event.contentAction);
                    if (utilityHover) {
                        playerPanel.handleEvent(activeContext, new InventoryContentEvent(
                                "UtilityWheelHover".equals(event.contentAction)
                                        ? UtilitySlotSelector.HOVER : UtilitySlotSelector.UNHOVER,
                                event.payload, event.slotIndex));
                    }
                    inventoryPanels.handleEvent(activeContext, contentEvent);
                    trackCarrying(ref, store, event.contentAction);
                    if (("CompleteSourceRelease".equals(event.contentAction) || "CompleteUtilitySourceRelease".equals(event.contentAction))
                            && !inventoryPanels.isDragging()) {
                        // The client only drops when the button that picked the item up is released. The item was placed
                        // with another one, and opening the page again is what takes it off the cursor.
                        carrying = false;
                        refocus(ref, store);
                        return;
                    }
                    if ("HoverSource".equals(event.contentAction) || "UnhoverSource".equals(event.contentAction)
                            || "UtilityWheelHover".equals(event.contentAction) || "UtilityWheelUnhover".equals(event.contentAction)) {
                        if (!inventoryPanels.hasPendingReleasedSources()) {
                            var commands = new UICommandBuilder();
                            if (utilityHover) playerPanel.refresh(activeContext, commands, "#PlayerPanelHost");
                            inventoryPanels.refreshDropAction(activeContext, commands);
                            sendPresentationUpdate(ref, store, commands);
                            return;
                        }
                    }
                    if (!inventoryPanels.hasPendingReleasedSources()
                            && ("DragSource".equals(event.contentAction) || "UtilityWheelDragSource".equals(event.contentAction)
                            || "CancelDrag".equals(event.contentAction)
                            || ("DragPress".equals(event.contentAction) && !contentEvent.rightMouseButton()))) {
                        var commands = new UICommandBuilder();
                        inventoryPanels.refreshDropAction(activeContext, commands);
                        sendPresentationUpdate(ref, store, commands);
                        return;
                    }
                    requestRefresh();
                    return;
                }
                if (PLAYER_PANEL.equals(event.pageId)) {
                    if (UtilitySlotSelector.HOVER.equals(event.contentAction)) {
                        var index = UtilitySlotSelector.parseSlot(event.payload);
                        if (index != null && index >= 0) inventoryPanels.observeUtilityHover(index, false);
                        else if (index != null) inventoryPanels.leaveUtilityWheel(); // the clear button
                    } else if (UtilitySlotSelector.CLOSE.equals(event.contentAction)
                            || UtilitySlotSelector.SELECT.equals(event.contentAction)) {
                        inventoryPanels.leaveUtilityWheel();
                    } else if (UtilitySlotSelector.HOVER_CENTER.equals(event.contentAction)
                            || UtilitySlotSelector.OPEN.equals(event.contentAction)) {
                        inventoryPanels.observeUtilityHover(null, true);
                    }
                    if (playerPanel.handleEvent(activeContext, contentEvent)) {
                        if (UtilitySlotSelector.isPresentationEvent(event.contentAction)) {
                            var commands = new UICommandBuilder();
                            playerPanel.refresh(activeContext, commands, "#PlayerPanelHost");
                            inventoryPanels.refreshDropAction(activeContext, commands);
                            sendPresentationUpdate(ref, store, commands);
                        } else requestRefresh();
                    }
                    return;
                }

                if (activeContent != null && (hostedView != null || activeRegistration == registry.getPageRegistration(pageId))
                        && Objects.equals(pageId, event.pageId)) {
                    activeContent.handleEvent(activeContext, contentEvent);
                    requestRefresh();
                }
            }
            default -> { }
        }
    }

    public boolean tryHandleInventoryInput(Ref<EntityStore> ref, Store<EntityStore> store, String rawData) {
        if (rawData == null || !isActive(ref, store)) return false;
        Event event;
        var extraInfo = ExtraInfo.THREAD_LOCAL.get();
        try {
            event = Event.CODEC.decodeJson(new RawJsonReader(rawData.toCharArray()), extraInfo);
        } catch (IOException failure) {
            throw new RuntimeException(failure);
        }
        extraInfo.getValidationResults().logOrThrowValidatorExceptions(LOGGER);
        if (!"Content".equals(event.action)
                || !(INVENTORY_PANELS.equals(event.pageId) || PLAYER_PANEL.equals(event.pageId))) return false;
        handleDataEvent(ref, store, event);
        return true;
    }

    public void dropHoveredItem(Ref<EntityStore> ref, Store<EntityStore> store, DropItemStack packet) {
        String payload = packet != null ? (packet.inventorySectionId + ":" + packet.slotId) : "";
        dropHoveredItem(ref, store, payload, packet != null ? packet.quantity : null);
    }

    /** A null quantity drops the whole stack. */
    private void dropHoveredItem(Ref<EntityStore> ref, Store<EntityStore> store, String payload, Integer quantity) {
        if (dismissed || !isActive(ref, store) || !remainInAdventure(ref, store)) return;
        var amount = quantity == null ? null : new InventoryDragData(null, null, null, null, null, quantity, null, null);
        inventoryPanels.handleEvent(activeContext, new InventoryContentEvent("DropHovered", payload, null, amount, null));
        requestRefresh();
    }

    private void dropKeyPressed(Ref<EntityStore> ref, Store<EntityStore> store) {
        int press = ++dropPresses;
        dropWaiting = true;
        // An input method can keep the letter to itself.
        Runnable withoutLetter = () -> runOnWorld(store.getExternalData().getWorld(), () -> {
            if (press == dropPresses) dropKeyTyped(ref, store, null);
        });
        try {
            CustomInventoryPlugin.get().getTaskRegistry().schedule(withoutLetter, DROP_LETTER_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (IllegalStateException | RejectedExecutionException pluginStopped) {
            LOGGER.atFine().log("Drop key ignored: the plugin is stopping");
        }
    }

    private void dropKeyTyped(Ref<EntityStore> ref, Store<EntityStore> store, String text) {
        if (!dropWaiting) return;
        dropWaiting = false;
        long sinceShift = lastShiftNanos == 0 ? -1 : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastShiftNanos);
        boolean stack = dropsWholeStack(text, sinceShift);
        if (!stack) lastShiftNanos = 0;
        if (carrying || inventoryPanels.isDragging()) return;
        dropHoveredItem(ref, store, "", stack ? null : 1);
    }

    /**
     * @param text what the key field holds after the press, or null when it did not change
     * @param millisSinceShift since the last Shift press or repeat, negative when there was none since a press without Shift
     */
    static boolean dropsWholeStack(String text, long millisSinceShift) {
        if (millisSinceShift < 0) return false; // A capital letter without Shift is Caps Lock.
        if (text != null && !text.isEmpty()) {
            char letter = text.charAt(text.length() - 1);
            if (Character.isUpperCase(letter)) return true;
            if (Character.isLowerCase(letter)) return false;
        }
        return millisSinceShift <= SHIFT_REPEAT_MILLIS;
    }

    /** Opens the utility quick-select wheel, or closes it when it is open. Call on the world thread. */
    public void toggleUtilityWheel(Ref<EntityStore> ref, Store<EntityStore> store) {
        if (dismissed || !isActive(ref, store) || !remainInAdventure(ref, store)) return;
        boolean opening = !playerPanel.isUtilityWheelOpen();
        if (opening) inventoryPanels.observeUtilityHover(null, true);
        else inventoryPanels.leaveUtilityWheel();
        playerPanel.handleEvent(activeContext, new InventoryContentEvent(
                opening ? UtilitySlotSelector.OPEN : UtilitySlotSelector.CLOSE, "", null));
        var commands = new UICommandBuilder();
        playerPanel.refresh(activeContext, commands, "#PlayerPanelHost");
        inventoryPanels.refreshDropAction(activeContext, commands);
        sendPresentationUpdate(ref, store, commands);
    }

    /** AutoFocus only works when the field is mounted, so a new field is also how it gets the focus back. */
    private void mountKeyField(UICommandBuilder commands, UIEventBuilder events) {
        keyFieldMountNanos = System.nanoTime();
        commands.append(KEY_FIELD_HOST, "Inventory/KeyCatcher.ui");
        String mount = Integer.toString(++keyFieldMount);
        var field = new InventoryEventBindings(events, KEY_FIELD_HOST, INVENTORY_PANELS, pageInstanceId);
        // Only text fields accept KeyDown: the client disconnects when another element binds it.
        field.bind(CustomUIEventBindingType.KeyDown, "#KeyCatcher", "KeyFieldDown", mount, false);
        field.addEventBinding(CustomUIEventBindingType.ValueChanged, "#KeyCatcher",
                new EventData().append("Action", "KeyFieldTyped").append("Target", mount).append("@Text", "#KeyCatcher.Value"), false);
        field.bind(CustomUIEventBindingType.FocusLost, "#KeyCatcher", "KeyFieldBlurred", mount, false);
        field.bind(CustomUIEventBindingType.FocusGained, "#TabCatcher", "KeyFieldTabbed", mount, false);
    }

    private void handleKeyField(Ref<EntityStore> ref, Store<EntityStore> store, Event event) {
        switch (event.contentAction) {
            case "KeyFieldDown" -> {
                if (event.keycode == null) return;
                boolean repeat = Boolean.TRUE.equals(event.repeat);
                // The client keeps a carried item on the cursor, so do not change its slot meanwhile.
                boolean dragging = carrying || inventoryPanels.isDragging();
                switch (event.keycode) {
                    case LEFT_SHIFT, RIGHT_SHIFT -> {
                        long now = System.nanoTime();
                        lastShiftNanos = now;
                        // The interval between repeats, so that a slow repeat rate does not end a drag.
                        if (repeat && shiftKeyRepeat && now - shiftKeyNanos < TimeUnit.MILLISECONDS.toNanos(500))
                            shiftRepeatNanos = now - shiftKeyNanos;
                        shiftKeyNanos = now;
                        shiftKeyRepeat = repeat;
                    }
                    case (int) 'g' -> { if (!repeat && !dragging) dropKeyPressed(ref, store); }
                    case (int) 't' -> {
                        if (repeat || dragging) return;
                        inventoryPanels.handleEvent(activeContext, new InventoryContentEvent("Sort", "", null));
                        backpackKey("SortBackpack");
                        requestRefresh();
                    }
                    // The game's default keys for the same buttons on a chest.
                    case (int) 'q' -> { if (!repeat && !dragging) backpackKey("TakeAll"); }
                    case (int) 'e' -> { if (!repeat && !dragging) backpackKey("PutAll"); }
                    case (int) 'r' -> { if (!repeat && !dragging) backpackKey("QuickStack"); }
                    case (int) 'z' -> { if (!repeat) toggleUtilityWheel(ref, store); }
                    // Number keys over a slot swap it with that hotbar slot. Only the digits: the field gets raw keys, so
                    // a hotbar slot bound to something else in the game settings cannot be followed.
                    default -> {
                        if (event.keycode >= '1' && event.keycode <= '9' && !repeat && !dragging) {
                            inventoryPanels.handleEvent(activeContext, new InventoryContentEvent("HotbarKey",
                                    Integer.toString(event.keycode - '1'), null));
                            requestRefresh();
                        }
                    }
                }
            }
            case "KeyFieldTyped" -> dropKeyTyped(ref, store, event.textValue);
            case "KeyFieldTabbed" -> {
                // Tab sends no KeyDown of its own.
                if (Integer.toString(keyFieldMount).equals(event.payload)) close(ref, store);
            }
            case "KeyFieldDismissed" -> close(ref, store);
            case "KeyFieldBlurred" -> {
                if (!Integer.toString(keyFieldMount).equals(event.payload)) return;
                focusReleased(ref, store);
            }
            case "KeyFieldSearchFocused" -> searchFocused = true;
            case "KeyFieldSearchBlurred" -> {
                searchFocused = false;
                focusReleased(ref, store);
            }
            default -> { }
        }
    }

    /** Does what the backpack header button does. Nothing happens while another page is shown. */
    /** The backpack's header keys, which the belt page shares. */
    private void backpackKey(String action) {
        if (!(activeContent instanceof BackpackInventoryContent || activeContent instanceof BeltInventoryContent)
                || activeRegistration != registry.getPageRegistration(pageId)) return;
        activeContent.handleEvent(activeContext, new InventoryContentEvent(action, "", null));
    }

    /**
     * The client does not report that an item was picked up. It only reports that the text field lost the focus, so
     * over an item that counts as a pick-up until a drop or a cancel arrives.
     */
    private void focusReleased(Ref<EntityStore> ref, Store<EntityStore> store) {
        boolean quickMoved = System.nanoTime() - lastQuickMoveNanos < TimeUnit.MILLISECONDS.toNanos(KEY_FIELD_REFOCUS_MILLIS);
        if (!quickMoved && inventoryPanels.isPointerOnItem()) carrying = true;
        scheduleKeyFieldFocus(ref, store, KEY_FIELD_REFOCUS_MILLIS);
    }

    private void trackCarrying(Ref<EntityStore> ref, Store<EntityStore> store, String action) {
        switch (action == null ? "" : action) {
            case "DragPress", "UtilityWheelDragPress" -> carrying = true;
            // DragSource is a click that picked nothing up, for example on an empty slot.
            case "DragSource", "UtilityWheelDragSource", "Drop", "UtilityWheelDrop", "DropOutside", "CancelDrag", "DropSelected" -> {
                carrying = inventoryPanels.isDragging();
                // At once: the next pick-up is not reported unless the field has the focus again.
                if (!carrying) scheduleKeyFieldFocus(ref, store, 0);
            }
            default -> { }
        }
    }

    /** Waits for the search box to report its focus. Extensions can have text fields of their own, so leave those alone. */
    private void scheduleKeyFieldFocus(Ref<EntityStore> ref, Store<EntityStore> store, long delayMillis) {
        int mount = keyFieldMount;
        Runnable focus = () -> runOnWorld(store.getExternalData().getWorld(), () -> {
            if (dismissed || closing || searchFocused || mount != keyFieldMount || hostedView != null || !extensions.isEmpty()
                    || !isActive(ref, store)) return;
            // When the focus moves while an item is carried, the client never sends the drop and the item stays on the cursor.
            boolean quickMoving = System.nanoTime() - lastQuickMoveNanos < TimeUnit.MILLISECONDS.toNanos(KEY_FIELD_REFOCUS_MILLIS * 2);
            if (carrying || inventoryPanels.isDragging() || quickMoving) {
                scheduleKeyFieldFocus(ref, store, KEY_FIELD_REFOCUS_MILLIS);
                return;
            }
            var commands = new UICommandBuilder();
            var events = new UIEventBuilder();
            commands.clear(KEY_FIELD_HOST);
            mountKeyField(commands, events);
            store.getComponent(ref, Player.getComponentType()).getPageManager().updateLegacyCustomPage(
                    new CustomPage(getClass().getName(), false, false, getLifetime(), commands.getCommands(), events.getEvents()));
        });
        try {
            CustomInventoryPlugin.get().getTaskRegistry().schedule(focus, delayMillis, TimeUnit.MILLISECONDS);
        } catch (IllegalStateException | RejectedExecutionException pluginStopped) {
            LOGGER.atFine().log("Key field not focused again: the plugin is stopping");
        }
    }

    public void smartMoveItem(Ref<EntityStore> ref, Store<EntityStore> store, SmartMoveItemStack packet) {
        if (dismissed || closing || !isActive(ref, store) || !remainInAdventure(ref, store) || packet == null) return;
        carrying = false;
        lastQuickMoveNanos = System.nanoTime();
        inventoryPanels.handleEvent(activeContext, new InventoryContentEvent("QuickMove",
                Integer.toString(packet.fromSectionId), packet.fromSlotId));
        if (inventoryPanels.isShiftSweeping()) {
            sweepStartNanos = lastQuickMoveNanos;
            watchShiftSweep(ref, store, ++sweepWatch);
        }
        requestRefresh();
    }

    private void watchShiftSweep(Ref<EntityStore> ref, Store<EntityStore> store, int watch) {
        Runnable check = () -> runOnWorld(store.getExternalData().getWorld(), () -> {
            if (watch != sweepWatch || dismissed || closing || !isActive(ref, store) || !inventoryPanels.isShiftSweeping()) return;
            if (!shiftStillHeld(System.nanoTime())) inventoryPanels.endShiftSweep();
            else watchShiftSweep(ref, store, watch);
        });
        try {
            CustomInventoryPlugin.get().getTaskRegistry().schedule(check, SWEEP_CHECK_MILLIS, TimeUnit.MILLISECONDS);
        } catch (IllegalStateException | RejectedExecutionException pluginStopped) {
            inventoryPanels.endShiftSweep();
        }
    }

    private boolean shiftStillHeld(long now) {
        // The click took the focus from the key field, which hears no keys until it is mounted again.
        if (keyFieldMountNanos < sweepStartNanos
                || now - keyFieldMountNanos < TimeUnit.MILLISECONDS.toNanos(SWEEP_FOCUS_GRACE_MILLIS)) return true;
        long limit = shiftKeyRepeat
                ? Math.max(TimeUnit.MILLISECONDS.toNanos(SHIFT_REPEAT_GAP_MILLIS), shiftRepeatNanos * 2 + TimeUnit.MILLISECONDS.toNanos(50))
                : TimeUnit.MILLISECONDS.toNanos(SHIFT_FIRST_REPEAT_MILLIS);
        return shiftKeyNanos != 0 && now - shiftKeyNanos < limit;
    }

    private void sendPresentationUpdate(Ref<EntityStore> ref, Store<EntityStore> store, UICommandBuilder commands) {
        if (commands.getCommands().length == 0) return;
        store.getComponent(ref, Player.getComponentType()).getPageManager().updateLegacyCustomPage(
                new CustomPage(getClass().getName(), false, false, getLifetime(),
                        commands.getCommands(), new UIEventBuilder().getEvents()));
    }

    public static boolean acceptsEvent(String mountedSession, String eventSession) {
        return mountedSession != null && mountedSession.equals(eventSession);
    }

    private boolean isActive(Ref<EntityStore> ref, Store<EntityStore> store) {
        if (!ref.isValid() || ref.getStore() != store) return false;
        var context = activeContext;
        if (context == null || context.ref() != ref || context.store() != store) return false;
        var player = store.getComponent(ref, Player.getComponentType());
        return player != null && player.getPageManager().getCustomPage() == this;
    }

    private boolean remainInAdventure(Ref<EntityStore> ref, Store<EntityStore> store) {
        var player = store.getComponent(ref, Player.getComponentType());
        if (player != null && (hostedView != null || player.getGameMode() == GameMode.Adventure)) return true;
        if (isActive(ref, store)) player.getPageManager().setPage(ref, store, Page.None);
        return false;
    }

    public boolean canRefocus(Ref<EntityStore> ref, Store<EntityStore> store) {
        return !dismissed && isActive(ref, store);
    }

    public boolean isHostedView() { return hostedView != null; }

    private void requestRefresh() {
        if (dismissed) return;
        if (!refreshQueued.compareAndSet(false, true)) return;
        var ref = playerRef.getReference();
        if (ref == null || !ref.isValid()) {
            refreshQueued.set(false);
            return;
        }
        var store = ref.getStore();
        var retainedContext = activeContext;
        if (retainedContext != null && retainedContext.store() != store) {
            refreshQueued.set(false);
            closeForWorldRemoval(retainedContext.store().getExternalData().getWorld());
            return;
        }
        try { store.getExternalData().getWorld().execute(() -> {
            refreshQueued.set(false);
            if (dismissed || closing || !isActive(ref, store) || !remainInAdventure(ref, store)) return;
            activeContext = createContext(ref, store);
            var commands = new UICommandBuilder();
            var events = new UIEventBuilder();
            try {
                render(commands, events, false);
            } catch (RuntimeException failure) {
                LOGGER.atWarning().withCause(failure).log("Failed to refresh custom inventory");
                var player = store.getComponent(ref, Player.getComponentType());
                if (player != null && isActive(ref, store)) player.getPageManager().setPage(ref, store, Page.None);
                else onDismiss(ref, store);
                return;
            }

            var player = store.getComponent(ref, Player.getComponentType());
            if (player != null && isActive(ref, store)) {
                player.getPageManager().updateLegacyCustomPage(new CustomPage(getClass().getName(),
                        false, false, getLifetime(), commands.getCommands(), events.getEvents()));
            }
        }); } catch (RuntimeException worldStopped) {
            refreshQueued.set(false);
        }
    }

    public void refreshRegistrations() { requestRefresh(); }

    private void startPanelRefresh() {
        if (panelRefresh != null) return;
        try {
            panelRefresh = CustomInventoryPlugin.get().getTaskRegistry().scheduleAtFixedRate(this::refreshPanel, 1, 1, TimeUnit.SECONDS);
        } catch (IllegalStateException | RejectedExecutionException pluginStopped) {
            // The plugin is not enabled: the panel keeps its last state.
        }
    }

    private void refreshPanel() {
        if (dismissed || !panelRefreshQueued.compareAndSet(false, true)) return;
        var context = activeContext;
        if (context == null) { panelRefreshQueued.set(false); return; }
        try {
            context.store().getExternalData().getWorld().execute(() -> {
                try {
                    if (dismissed || closing || playerRef.getReference() != context.ref() || !isActive(context.ref(), context.store())
                            || !remainInAdventure(context.ref(), context.store())) return;
                    var commands = new UICommandBuilder();
                    playerPanel.refresh(context, commands, "#PlayerPanelHost");
                    inventoryPanels.refreshHotbar(context, commands, "#InventoryShell");
                    inventoryPanels.refreshUtility(context, commands, "#InventoryShell");
                    var tabs = readNativeTabState(context);
                    if (!tabs.equals(nativeTabState)) {
                        if (nativeTabState != null && (tabs.memoryCapacity() != nativeTabState.memoryCapacity()
                                || tabs.backpackCapacity() != nativeTabState.backpackCapacity()
                                || tabs.beltCapacity() != nativeTabState.beltCapacity())) requestRefresh();
                        else { writeNativeBadges(commands, tabs); nativeTabState = tabs; }
                    }
                    if (activeContent instanceof CollectedMemoriesContent memories && memories.needsRefresh(context)) requestRefresh();
                    if (commands.getCommands().length == 0) return;
                    var player = context.store().getComponent(context.ref(), Player.getComponentType());
                    player.getPageManager().updateLegacyCustomPage(new CustomPage(getClass().getName(),
                            false, false, getLifetime(), commands.getCommands(), new UIEventBuilder().getEvents()));
                } catch (RuntimeException failure) {
                    LOGGER.atWarning().withCause(failure).log("Failed to update inventory player panel");
                } finally {
                    panelRefreshQueued.set(false);
                }
            });
        } catch (RuntimeException failure) {
            panelRefreshQueued.set(false);
            LOGGER.atWarning().withCause(failure).log("Failed to queue inventory player panel update");
        }
    }

    private void dismissContent() {
        var content = activeContent;
        activeContent = null;
        activeDefinition = null;
        activeRegistration = null;
        if (content != null) content.onDismiss(activeContext);
    }

    @Override
    public void onDismiss(Ref<EntityStore> ref, Store<EntityStore> store) {
        if (dismissed) return;
        var context = activeContext;
        if (context != null) {
            var world = context.store().getExternalData().getWorld();
            if (!world.isInThread()) {
                world.execute(() -> onDismiss(context.ref(), context.store()));
                return;
            }
        }
        dismissed = true;
        if (panelRefresh != null) { panelRefresh.cancel(false); panelRefresh = null; }
        try {
            try { dismissContent(); }
            finally { inventoryPanels.onDismiss(activeContext); }
        } finally {
            for (var extension : extensions.values()) closeExtension(extension.extension(), extension.context());
            extensions.clear();
            if (viewExtension != null && viewExtensionMounted) closeExtension(viewExtension, activeContext);
            mountedButtons.clear();
            mountedPages.clear();
            activeContext = null;
            dismissedCallback.accept(this);
        }
    }

    public void closeForShutdown() {
        var ref = playerRef.getReference();
        var retainedContext = activeContext;
        if (retainedContext == null) return;
        var store = retainedContext.store();
        var contextRef = retainedContext.ref();
        runOnWorld(store.getExternalData().getWorld(), () -> {
            if (dismissed) return;
            if (ref != null && isActive(ref, store)) {
                store.getComponent(ref, Player.getComponentType()).getPageManager().setPage(ref, store, Page.None);
            } else onDismiss(contextRef, store);
        });
    }

    public boolean belongsTo(PlayerRef player) { return playerRef == player; }

    public void closeForWorldRemoval(World world) {
        var retainedContext = activeContext;
        if (retainedContext == null || retainedContext.store().getExternalData().getWorld() != world) return;
        runOnWorld(world, () -> {
            if (!dismissed && activeContext != null && activeContext.store() == retainedContext.store())
                onDismiss(retainedContext.ref(), retainedContext.store());
        });
    }

    public static final class Event {
        public static final String SEARCH_QUERY = "@SearchQuery";

        private static final Codec<Integer> OPTIONAL_INTEGER = new FunctionCodec<>(Codec.INTEGER, value -> value, value -> value);

        private static final Codec<String> MOUSE_BUTTON = new Codec<>() {
            @Override
            public String decode(org.bson.BsonValue value, ExtraInfo info) {
                if (value == null || value.isNull()) return null;
                if (value.isString()) return value.asString().getValue();
                if (value.isNumber()) return Integer.toString(value.asNumber().intValue());
                return null;
            }

            @Override
            public org.bson.BsonValue encode(String value, ExtraInfo info) {
                return value == null ? org.bson.BsonNull.VALUE : new org.bson.BsonString(value);
            }

            @Override
            public com.hypixel.hytale.codec.schema.config.Schema toSchema(com.hypixel.hytale.codec.schema.SchemaContext context) {
                return Codec.STRING.toSchema(context);
            }
        };

        private static final Codec<String> UI_MOUSE_BUTTON = new FunctionCodec<>(MOUSE_BUTTON,
                value -> value == null ? null : switch (value) {
                    case "0", "1" -> "Left";
                    case "2" -> "Middle";
                    case "3" -> "Right";
                    case "4" -> "XButton1";
                    case "5" -> "XButton2";
                    default -> value;
                }, value -> value);
        public static final BuilderCodec<Event> CODEC = BuilderCodec.builder(Event.class, Event::new)
                .append(new KeyedCodec<>("Action", Codec.STRING), (d, v) -> d.action = v, d -> d.action).add()
                .append(new KeyedCodec<>("Target", Codec.STRING), (d, v) -> d.target = v, d -> d.target).add()
                .append(new KeyedCodec<>("PageId", Codec.STRING), (d, v) -> d.pageId = v, d -> d.pageId).add()
                .append(new KeyedCodec<>("SessionId", Codec.STRING), (d, v) -> d.sessionId = v, d -> d.sessionId).add()
                .append(new KeyedCodec<>("ContentAction", Codec.STRING), (d, v) -> d.contentAction = v, d -> d.contentAction).add()
                .append(new KeyedCodec<>("Payload", Codec.STRING), (d, v) -> d.payload = v, d -> d.payload).add()
                .append(new KeyedCodec<>(SEARCH_QUERY, Codec.STRING), (d, v) -> d.searchQuery = v, d -> d.searchQuery).add()
                .append(new KeyedCodec<>("@Text", Codec.STRING), (d, v) -> d.textValue = v, d -> d.textValue).add()
                .append(new KeyedCodec<>("@Color", Codec.STRING), (d, v) -> d.colorValue = v, d -> d.colorValue).add()
                .append(new KeyedCodec<>("@Choice", Codec.STRING), (d, v) -> d.choiceValue = v, d -> d.choiceValue).add()
                .append(new KeyedCodec<>("@Checked", Codec.BOOLEAN), (d, v) -> d.checkedValue = v, d -> d.checkedValue).add()
                .append(new KeyedCodec<>("Keycode", OPTIONAL_INTEGER), (d, v) -> d.keycode = v, d -> d.keycode).add()
                .append(new KeyedCodec<>("Repeat", Codec.BOOLEAN), (d, v) -> d.repeat = v, d -> d.repeat).add()
                .append(new KeyedCodec<>("ShiftHeld", Codec.BOOLEAN), (d, v) -> d.shiftHeld = v, d -> d.shiftHeld).add()
                .append(new KeyedCodec<>("SlotIndex", OPTIONAL_INTEGER), (d, v) -> d.slotIndex = v, d -> d.slotIndex).add()
                .append(new KeyedCodec<>("PressedMouseButton", UI_MOUSE_BUTTON), (d, v) -> d.pressedMouseButton = v, d -> d.pressedMouseButton).add()
                .append(new KeyedCodec<>("DragPressedMouseButton", UI_MOUSE_BUTTON), (d, v) -> d.dragPressedMouseButton = v, d -> d.dragPressedMouseButton).add()
                .append(new KeyedCodec<>("MouseButton", MOUSE_BUTTON), (d, v) -> d.mouseButton = v, d -> d.mouseButton).add()
                .append(new KeyedCodec<>("ClickMouseButton", UI_MOUSE_BUTTON), (d, v) -> d.clickMouseButton = v, d -> d.clickMouseButton).add()
                .append(new KeyedCodec<>("Button", MOUSE_BUTTON), (d, v) -> d.button = v, d -> d.button).add()
                .append(new KeyedCodec<>("SourceInventorySectionId", OPTIONAL_INTEGER), (d, v) -> d.sourceInventorySectionId = v, d -> d.sourceInventorySectionId).add()
                .append(new KeyedCodec<>("SourceSlotId", OPTIONAL_INTEGER), (d, v) -> d.sourceSlotId = v, d -> d.sourceSlotId).add()
                .append(new KeyedCodec<>("DragSourceInventorySectionId", OPTIONAL_INTEGER), (d, v) -> d.dragSourceInventorySectionId = v, d -> d.dragSourceInventorySectionId).add()
                .append(new KeyedCodec<>("DragSourceSlotId", OPTIONAL_INTEGER), (d, v) -> d.dragSourceSlotId = v, d -> d.dragSourceSlotId).add()
                .append(new KeyedCodec<>("ItemStackId", Codec.STRING), (d, v) -> d.itemStackId = v, d -> d.itemStackId).add()
                .append(new KeyedCodec<>("ItemStackQuantity", OPTIONAL_INTEGER), (d, v) -> d.itemStackQuantity = v, d -> d.itemStackQuantity).add()
                .append(new KeyedCodec<>("DragItemStackId", Codec.STRING), (d, v) -> d.dragItemStackId = v, d -> d.dragItemStackId).add()
                .append(new KeyedCodec<>("DragItemStackQuantity", OPTIONAL_INTEGER), (d, v) -> d.dragItemStackQuantity = v, d -> d.dragItemStackQuantity).add()
                .build();
        public String action;
        public String target;
        public String pageId;
        public String sessionId;
        public String contentAction;
        public String payload;
        public String searchQuery;
        public String textValue;
        public String colorValue;
        public String choiceValue;
        public Boolean checkedValue;
        private Integer keycode;
        private Boolean repeat;
        public Boolean shiftHeld;
        public Integer slotIndex;
        public String pressedMouseButton;
        public String dragPressedMouseButton;
        public String mouseButton;
        public String clickMouseButton;
        public String button;
        public Integer sourceInventorySectionId;
        public Integer sourceSlotId;
        public Integer dragSourceInventorySectionId;
        public Integer dragSourceSlotId;
        public String itemStackId;
        public Integer itemStackQuantity;
        public String dragItemStackId;
        public Integer dragItemStackQuantity;

        public String resolvedMouseButton() {
            if (clickMouseButton != null) return clickMouseButton;
            if (mouseButton != null) return mouseButton;
            if (button != null) return button;
            if ("DragSource".equals(contentAction) || "UtilityWheelDragSource".equals(contentAction)) {
                if (pressedMouseButton != null) return pressedMouseButton;
                return dragPressedMouseButton;
            }

            return null;
        }

        public InventoryContentEvent headerContentEvent() {
            return new InventoryContentEvent(contentAction,
                    "FilterRecipes".equals(contentAction) && searchQuery != null ? searchQuery : payload,
                    slotIndex, dragData());
        }

        public Map<String, String> formValues() {
            var values = new HashMap<String, String>();
            if (textValue != null) values.put("@Text", textValue);
            if (colorValue != null) values.put("@Color", colorValue);
            if (choiceValue != null) values.put("@Choice", choiceValue);
            if (checkedValue != null) values.put("@Checked", checkedValue.toString());
            return values;
        }

        public InventoryDragData dragData() {
            return new InventoryDragData(sourceInventorySectionId, sourceSlotId,
                    dragSourceInventorySectionId, dragSourceSlotId, itemStackId, itemStackQuantity,
                    dragItemStackId, dragItemStackQuantity, dragPressedMouseButton);
        }
    }
}
