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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** Persists owner-taught Russian voice macros ("запомни: когда я говорю X — Y") in the world folder. */
public final class ToshaMacroStore {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type MAP_TYPE = new TypeToken<Map<String, Map<String, String>>>() {}.getType();

    private ToshaMacroStore() {}

    public static void put(MinecraftServer server, UUID owner, String trigger, String body) {
        if (server == null || owner == null || trigger == null || body == null) return;
        String normTrigger = normalize(trigger);
        if (normTrigger.isEmpty() || body.isBlank()) return;
        Map<String, Map<String, String>> all = loadAll(file(server));
        all.computeIfAbsent(owner.toString(), k -> new LinkedHashMap<>()).put(normTrigger, body.strip());
        writeAll(file(server), all);
    }

    public static boolean remove(MinecraftServer server, UUID owner, String trigger) {
        if (server == null || owner == null || trigger == null) return false;
        String normTrigger = normalize(trigger);
        Map<String, Map<String, String>> all = loadAll(file(server));
        Map<String, String> ownerMacros = all.get(owner.toString());
        if (ownerMacros == null || ownerMacros.remove(normTrigger) == null) return false;
        writeAll(file(server), all);
        return true;
    }

    public static Optional<String> match(MinecraftServer server, UUID owner, String utterance) {
        if (server == null || owner == null || utterance == null) return Optional.empty();
        String norm = normalize(utterance);
        if (norm.isEmpty()) return Optional.empty();
        Map<String, String> ownerMacros = loadAll(file(server)).get(owner.toString());
        if (ownerMacros == null) return Optional.empty();
        return Optional.ofNullable(ownerMacros.get(norm));
    }

    public static Map<String, String> list(MinecraftServer server, UUID owner) {
        if (server == null || owner == null) return Map.of();
        Map<String, String> ownerMacros = loadAll(file(server)).get(owner.toString());
        return ownerMacros == null ? Map.of() : Collections.unmodifiableMap(ownerMacros);
    }

    private static String normalize(String text) {
        if (text == null) return "";
        return text.strip()
                .toLowerCase(Locale.ROOT)
                .replaceAll("[.!?,:;«»\"']+", " ")
                .replaceAll("\\s+", " ")
                .strip();
    }

    private static Path file(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("friendai").resolve("tosha-macros.json");
    }

    private static Map<String, Map<String, String>> loadAll(Path path) {
        if (!Files.isRegularFile(path)) {
            return new LinkedHashMap<>();
        }
        try {
            String json = Files.readString(path, StandardCharsets.UTF_8);
            Map<String, Map<String, String>> parsed = GSON.fromJson(json, MAP_TYPE);
            return parsed == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parsed);
        } catch (IOException | RuntimeException ignored) {
            return new LinkedHashMap<>();
        }
    }

    private static void writeAll(Path path, Map<String, Map<String, String>> all) {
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
