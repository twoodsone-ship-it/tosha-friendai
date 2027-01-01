package dev.friendai.server.agent.chat.tosha;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** Persists each companion's remembered personal bed ("это твоя кровать") inside the current world folder. */
public final class ToshaBedStore {
    public record SavedBed(String dimension, int x, int y, int z) {
        public BlockPos pos() {
            return new BlockPos(x, y, z);
        }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type MAP_TYPE = new TypeToken<Map<String, SavedBed>>() {}.getType();

    private ToshaBedStore() {}

    public static void save(MinecraftServer server, UUID companionUuid, SavedBed bed) {
        if (server == null || companionUuid == null || bed == null) {
            return;
        }
        Map<String, SavedBed> all = loadAll(file(server));
        all.put(companionUuid.toString(), bed);
        writeAll(file(server), all);
    }

    public static Optional<SavedBed> get(MinecraftServer server, UUID companionUuid) {
        if (server == null || companionUuid == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(loadAll(file(server)).get(companionUuid.toString()));
    }

    private static Path file(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("friendai").resolve("tosha-beds.json");
    }

    private static Map<String, SavedBed> loadAll(Path path) {
        if (!Files.isRegularFile(path)) {
            return new LinkedHashMap<>();
        }
        try {
            String json = Files.readString(path, StandardCharsets.UTF_8);
            Map<String, SavedBed> parsed = GSON.fromJson(json, MAP_TYPE);
            return parsed == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parsed);
        } catch (IOException | RuntimeException ignored) {
            return new LinkedHashMap<>();
        }
    }

    private static void writeAll(Path path, Map<String, SavedBed> all) {
        try {
            Files.createDirectories(path.getParent());
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(all), StandardCharsets.UTF_8);
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ignored) {
            try {
                Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
                Files.writeString(tmp, GSON.toJson(all), StandardCharsets.UTF_8);
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignoredAgain) {
                // Non-fatal persistence best effort.
            }
        }
    }
}
