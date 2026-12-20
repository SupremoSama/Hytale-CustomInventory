package com.supremosan.custominventory.api;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.FileNotFoundException;
import java.io.InputStream;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A mod's JSON settings in {@code mods/<directory>/}. A file missing there is first copied from the mod's jar, where
 * it sits at the root of the resources.
 */
public final class ModConfig {
    public static final Gson GSON = new Gson();
    public static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();

    private final String name;
    private final Path directory;
    private final Class<?> resources;

    private ModConfig(String name, Class<?> resources) {
        this.name = Objects.requireNonNull(name, "name");
        this.directory = Paths.get("mods", name);
        this.resources = Objects.requireNonNull(resources, "resources");
    }

    /** @param resources a class of the mod, whose class loader reads the default files from its jar */
    public static ModConfig of(String directory, Class<?> resources) {
        return new ModConfig(directory, resources);
    }

    public Path directory() {
        return directory;
    }

    public Path path(String fileName) {
        return directory.resolve(fileName);
    }

    public <T> T loadOrCreate(String fileName, Class<T> type, Logger logger) throws Exception {
        Path target = path(fileName);
        if (!Files.exists(target)) {
            Files.createDirectories(target.getParent());
            try (InputStream in = resources.getClassLoader().getResourceAsStream(fileName)) {
                if (in == null) throw new FileNotFoundException("Cannot find default resource '" + fileName + "' on classpath.");
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                logger.log(Level.INFO, "[" + name + "] Default config created at: " + target.toAbsolutePath());
            }
        }
        try (Reader reader = Files.newBufferedReader(target)) {
            T config = GSON.fromJson(reader, type);
            return config != null ? config : type.getDeclaredConstructor().newInstance();
        }
    }

    public <T> void save(String fileName, T config) throws Exception {
        Path target = path(fileName);
        Files.createDirectories(target.getParent());
        try (Writer writer = Files.newBufferedWriter(target, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            PRETTY_GSON.toJson(config, writer);
        }
    }

    /**
     * For a file that moved here from another mod: copies {@code mods/<oldDirectory>/<fileName>} the first time this
     * mod has none, so the server's edits carry over. The old file is left in place.
     *
     * @return whether the file was copied
     */
    public boolean adopt(String oldDirectory, String fileName, Logger logger) {
        Path target = path(fileName);
        Path previous = Paths.get("mods", oldDirectory).resolve(fileName);
        if (Files.exists(target) || !Files.isRegularFile(previous)) return false;
        try {
            Files.createDirectories(target.getParent());
            Files.copy(previous, target);
            logger.log(Level.INFO, "[" + name + "] Copied " + fileName + " from " + previous.toAbsolutePath());
            return true;
        } catch (Exception failure) {
            logger.log(Level.WARNING, "[" + name + "] Could not copy " + previous.toAbsolutePath(), failure);
            return false;
        }
    }
}
