package com.supremosan.custominventory.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.asset.common.CommonAsset;
import com.hypixel.hytale.server.core.asset.common.CommonAssetModule;
import com.hypixel.hytale.server.core.asset.common.CommonAssetRegistry;
import com.hypixel.hytale.server.core.asset.type.model.config.ModelAsset;
import com.supremosan.custominventory.render.PlayerModelRenderer;
import org.bson.BsonDocument;
import org.bson.BsonString;

import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Motion tracks that mods add to the player's movement animations, so the nodes they attach (a worn backpack, a hat's
 * tails, a tool hanging on a belt) sway while the player walks, runs or jumps. The tracks keep playing with an item
 * in hand.
 *
 * <p>Each mod gives a motion file: an object of motions by name, each with {@code sets} (the ids of the player
 * animation sets it moves), {@code duration} (the length its keys were written for) and {@code nodeAnimations}
 * (tracks by node name, as in a {@code .blockyanim}). The tracks of every mod are merged into one copy of each
 * player animation, so two mods that move the same set never replace each other's tracks. Keys are stretched to the
 * length of each animation they join.
 *
 * <p>Register from the plugin's {@code start()}, once the game's assets have loaded.
 */
public final class PlayerMotion {
    private static final HytaleLogger LOGGER = HytaleLogger.forEnclosingClass();
    private static final String PACK = "CustomInventory";
    private static final String OUTPUT = "Characters/Animations/CustomInventory/Motion/";
    private static final Map<String, JsonObject> MOTIONS = new LinkedHashMap<>();
    private static final Map<String, ModelAsset.AnimationSet> REGISTERED = new HashMap<>();

    private PlayerMotion() {
    }

    /**
     * Adds the motion file {@code file}, read with the class loader of {@code resources}, under {@code owner}; a
     * second call for the same owner replaces its tracks.
     *
     * @return how many player animation sets now carry the owner's tracks, 0 if the file could not be read
     */
    public static int register(String owner, Class<?> resources, String file) {
        Objects.requireNonNull(resources, "resources");
        Objects.requireNonNull(file, "file");
        JsonObject motions;
        try (var in = resources.getClassLoader().getResourceAsStream(file)) {
            if (in == null) throw new IOException("Missing " + file);
            motions = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (IOException | RuntimeException failure) {
            LOGGER.atWarning().withCause(failure).log("[CustomInventory] Could not read the motions of %s from %s", owner, file);
            return 0;
        }
        return register(owner, motions);
    }

    /** Adds {@code motions} under {@code owner}, as {@link #register(String, Class, String)} does. */
    public static synchronized int register(String owner, JsonObject motions) {
        Objects.requireNonNull(owner, "owner");
        MOTIONS.put(owner, Objects.requireNonNull(motions, "motions").deepCopy());
        rebuild();
        int sets = 0;
        for (var entry : motions.entrySet()) {
            for (JsonElement id : entry.getValue().getAsJsonObject().getAsJsonArray("sets")) {
                if (REGISTERED.containsKey(id.getAsString())) sets++;
            }
        }
        return sets;
    }

    /** Takes the tracks of {@code owner} out of the player's animations. */
    public static synchronized void unregister(String owner) {
        if (MOTIONS.remove(owner) != null) rebuild();
    }

    private static void rebuild() {
        var player = ModelAsset.getAssetMap().getAsset("Player");
        if (player == null) {
            LOGGER.atWarning().log("[CustomInventory] Player model not found, worn equipment will not move");
            return;
        }
        Map<String, List<JsonObject>> bySet = new LinkedHashMap<>();
        for (var motions : MOTIONS.values()) {
            for (var entry : motions.entrySet()) {
                var motion = entry.getValue().getAsJsonObject();
                for (JsonElement id : motion.getAsJsonArray("sets")) {
                    bySet.computeIfAbsent(id.getAsString(), ignored -> new ArrayList<>()).add(motion);
                }
            }
        }
        Map<String, ModelAsset.AnimationSet> next = new HashMap<>();
        for (var entry : bySet.entrySet()) {
            var original = player.getAnimationSetMap().get(entry.getKey());
            if (original == null) continue;
            try {
                next.put(entry.getKey(), withMotion(original, entry.getKey(), entry.getValue()));
            } catch (RuntimeException failure) {
                LOGGER.atWarning().withCause(failure).log("[CustomInventory] Could not add motion to %s", entry.getKey());
            }
        }
        for (var previous : REGISTERED.entrySet()) {
            if (!next.containsKey(previous.getKey())) PlayerModelRenderer.unregisterAnimationSet(previous.getKey(), previous.getValue());
        }
        for (var entry : next.entrySet()) PlayerModelRenderer.registerAnimationSet(entry.getKey(), entry.getValue());
        REGISTERED.clear();
        REGISTERED.putAll(next);
    }

    private static ModelAsset.AnimationSet withMotion(ModelAsset.AnimationSet original, String id, List<JsonObject> motions) {
        BsonDocument encoded = ModelAsset.AnimationSet.CODEC.encode(original).asDocument();
        int index = 0;
        for (var value : encoded.getArray("Animations")) {
            var animation = value.asDocument();
            String source = animation.getString("Animation").getValue();
            String target = OUTPUT + id + "_" + index++ + "_" + source.substring(source.lastIndexOf('/') + 1);
            merge(source, target, motions);
            animation.put("Animation", new BsonString(target));
        }
        return ModelAsset.AnimationSet.CODEC.decode(encoded);
    }

    private static void merge(String source, String target, List<JsonObject> motions) {
        var asset = CommonAssetRegistry.getByName(source);
        if (asset == null) throw new IllegalStateException("Missing animation: " + source);
        var merged = JsonParser.parseString(new String(asset.getBlob().join(), StandardCharsets.UTF_8)).getAsJsonObject();
        var nodes = merged.getAsJsonObject("nodeAnimations");
        for (var motion : motions) {
            double scale = merged.get("duration").getAsDouble() / motion.get("duration").getAsDouble();
            for (var track : motion.getAsJsonObject("nodeAnimations").entrySet()) {
                var copy = track.getValue().deepCopy().getAsJsonObject();
                if (scale != 1) for (var channel : copy.entrySet()) stretch(channel.getValue().getAsJsonArray(), scale);
                nodes.add(track.getKey(), copy);
            }
        }
        byte[] bytes = merged.toString().getBytes(StandardCharsets.UTF_8);
        CommonAssetModule.get().addCommonAsset(PACK, new MergedAnimation(target, bytes), false);
    }

    private static void stretch(JsonArray keys, double scale) {
        for (var key : keys) {
            var frame = key.getAsJsonObject();
            frame.addProperty("time", Math.round(frame.get("time").getAsDouble() * scale));
        }
    }

    private static final class MergedAnimation extends CommonAsset {
        private final byte[] bytes;

        private MergedAnimation(String name, byte[] bytes) {
            super(name, bytes);
            this.bytes = bytes;
        }

        @Override
        protected CompletableFuture<byte[]> getBlob0() {
            return CompletableFuture.completedFuture(bytes);
        }

        @Override
        protected MemorySegment readBlobPrefix(int length) {
            var segment = MemorySegment.ofArray(bytes);
            return segment.byteSize() > length ? segment.asSlice(0, length) : segment;
        }
    }
}
