package dev.friendai.client.vision;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import dev.friendai.FriendaiMod;
import dev.friendai.features.conversation.ToshaIntents;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

/**
 * Lightweight multimodal vision adapter backed by free-tier Gemini (`config/tosha-vision.json`).
 * Captures the main framebuffer on the render thread, downscales to {@code maxSide}, encodes PNG -> base64,
 * and asks Gemini for a brief 1–2 sentence Russian description on a background HTTP call (8 s timeout).
 */
public final class ToshaVision {
    private static final int DEFAULT_MAX_SIDE = 768;
    private static final String DEFAULT_MODEL = "gemini-3.1-flash-lite";
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final HttpClient HTTP =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

    private record Config(boolean enabled, String model, String apiKey, int maxSide) {
        static final Config DISABLED = new Config(false, DEFAULT_MODEL, "", DEFAULT_MAX_SIDE);
    }

    private static final Object CFG_LOCK = new Object();
    private static long lastModified = Long.MIN_VALUE;
    private static Config cachedConfig = Config.DISABLED;

    private ToshaVision() {}

    public static boolean shouldDescribe(String text) {
        return ToshaIntents.isVisionQuery(text) && isReady();
    }

    public static boolean isReady() {
        Config cfg = loadConfig();
        return cfg.enabled() && !cfg.apiKey().isBlank() && !cfg.model().isBlank();
    }

    /** Captures a downscaled screenshot and asks Gemini to describe it concisely in Russian. */
    public static CompletableFuture<Optional<String>> describeAsync(String userQuestion) {
        Config cfg = loadConfig();
        if (!cfg.enabled() || cfg.apiKey().isBlank()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        Minecraft mc;
        try {
            mc = Minecraft.getInstance();
        } catch (RuntimeException | LinkageError ignored) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        if (mc == null || mc.gameRenderer == null || mc.level == null) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        CompletableFuture<byte[]> pngFuture = new CompletableFuture<>();
        mc.execute(() -> {
            try {
                Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), image -> {
                    try (image) {
                        byte[] bytes = encodeScaledPng(image, cfg.maxSide());
                        pngFuture.complete(bytes);
                    } catch (Throwable error) {
                        pngFuture.completeExceptionally(error);
                    }
                });
            } catch (Throwable error) {
                pngFuture.completeExceptionally(error);
            }
        });
        return pngFuture
                .orTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .thenCompose(pngBytes -> requestDescription(cfg, pngBytes, userQuestion))
                .exceptionally(error -> {
                    FriendaiMod.LOGGER.debug(
                            "ToshaVision failed: {}", error.getClass().getSimpleName());
                    return Optional.empty();
                });
    }

    private static byte[] encodeScaledPng(NativeImage source, int maxSide) throws IOException {
        int srcW = source.getWidth();
        int srcH = source.getHeight();
        int bounded = Math.max(128, Math.min(1280, maxSide));
        double scale = Math.min(1.0, (double) bounded / Math.max(srcW, srcH));
        int dstW = Math.max(1, (int) Math.round(srcW * scale));
        int dstH = Math.max(1, (int) Math.round(srcH * scale));
        Path tmp = Files.createTempFile("tosha-vision-", ".png");
        try {
            if (dstW != srcW || dstH != srcH) {
                try (NativeImage resized = new NativeImage(dstW, dstH, false)) {
                    source.resizeSubRectTo(0, 0, srcW, srcH, resized);
                    resized.writeToFile(tmp);
                }
            } else {
                source.writeToFile(tmp);
            }
            return Files.readAllBytes(tmp);
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // Best-effort temp cleanup.
            }
        }
    }

    private static CompletableFuture<Optional<String>> requestDescription(
            Config cfg, byte[] pngBytes, String userQuestion) {
        String b64 = Base64.getEncoder().encodeToString(pngBytes);
        JsonObject inline = new JsonObject();
        inline.addProperty("mime_type", "image/png");
        inline.addProperty("data", b64);

        JsonObject imagePart = new JsonObject();
        imagePart.add("inline_data", inline);

        String prompt = "Опиши кратко по-русски (1-2 предложения), что видно на скриншоте Minecraft, "
                + "с учётом вопроса игрока: "
                + (userQuestion == null ? "" : userQuestion);
        JsonObject textPart = new JsonObject();
        textPart.addProperty("text", prompt);

        JsonArray parts = new JsonArray();
        parts.add(textPart);
        parts.add(imagePart);

        JsonObject content = new JsonObject();
        content.addProperty("role", "user");
        content.add("parts", parts);

        JsonArray contents = new JsonArray();
        contents.add(content);

        JsonObject genConfig = new JsonObject();
        genConfig.addProperty("maxOutputTokens", 180);
        genConfig.addProperty("temperature", 0.3);

        JsonObject body = new JsonObject();
        body.add("contents", contents);
        body.add("generationConfig", genConfig);

        URI uri = URI.create(
                "https://generativelanguage.googleapis.com/v1beta/models/" + cfg.model() + ":generateContent");
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", cfg.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();

        return HTTP.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenApply(resp -> {
                    if (resp.statusCode() != 200) {
                        FriendaiMod.LOGGER.debug("ToshaVision HTTP {}", resp.statusCode());
                        return Optional.empty();
                    }
                    return parseDescription(resp.body());
                });
    }

    private static Optional<String> parseDescription(String rawJson) {
        try {
            JsonObject root = JsonParser.parseString(rawJson).getAsJsonObject();
            JsonArray candidates = root.getAsJsonArray("candidates");
            if (candidates == null || candidates.isEmpty()) return Optional.empty();
            JsonObject content = candidates.get(0).getAsJsonObject().getAsJsonObject("content");
            if (content == null) return Optional.empty();
            JsonArray parts = content.getAsJsonArray("parts");
            if (parts == null) return Optional.empty();
            StringBuilder out = new StringBuilder();
            for (JsonElement el : parts) {
                JsonObject part = el.getAsJsonObject();
                if (part.has("thought") && part.get("thought").getAsBoolean()) continue;
                if (part.has("text") && part.get("text").isJsonPrimitive()) {
                    out.append(part.get("text").getAsString());
                }
            }
            String text = out.toString().replaceAll("\\s+", " ").strip();
            if (text.isEmpty()) return Optional.empty();
            if (text.length() > 300) {
                text = text.substring(0, 297) + "...";
            }
            return Optional.of(text);
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private static Config loadConfig() {
        Path file;
        try {
            file = FabricLoader.getInstance().getConfigDir().resolve("tosha-vision.json");
        } catch (RuntimeException | LinkageError ignored) {
            return Config.DISABLED;
        }
        synchronized (CFG_LOCK) {
            try {
                if (!Files.isRegularFile(file)) {
                    lastModified = -1L;
                    cachedConfig = Config.DISABLED;
                    return cachedConfig;
                }
                long mtime = Files.getLastModifiedTime(file).toMillis();
                if (mtime == lastModified) {
                    return cachedConfig;
                }
                lastModified = mtime;
                JsonObject obj = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8))
                        .getAsJsonObject();
                boolean enabled = obj.has("enabled") && obj.get("enabled").getAsBoolean();
                String model = obj.has("model") && !obj.get("model").isJsonNull()
                        ? obj.get("model").getAsString().strip()
                        : DEFAULT_MODEL;
                String rawKey = obj.has("apiKey") && !obj.get("apiKey").isJsonNull()
                        ? obj.get("apiKey").getAsString().strip()
                        : "";
                String key = rawKey.startsWith("env:")
                        ? Optional.ofNullable(System.getenv(rawKey.substring(4)))
                                .orElse("")
                        : rawKey;
                int maxSide = obj.has("maxSide") && !obj.get("maxSide").isJsonNull()
                        ? obj.get("maxSide").getAsInt()
                        : DEFAULT_MAX_SIDE;
                cachedConfig = new Config(enabled, model, key, maxSide);
                return cachedConfig;
            } catch (IOException | RuntimeException ignored) {
                cachedConfig = Config.DISABLED;
                return cachedConfig;
            }
        }
    }
}
