package dev.friendai.client.audio;

import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig;
import dev.friendai.features.speech.PcmConverter;
import dev.friendai.features.speech.tts.RussianSpeechNormalizer;
import dev.friendai.features.speech.tts.SpeechEngine;
import dev.friendai.features.speech.tts.TtsClip;
import dev.friendai.features.speech.tts.VoiceModel;
import dev.friendai.foundation.text.UserFacingException;
import dev.friendai.foundation.text.UserMessage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * Piper voices running locally through sherpa-onnx. Loading is lazy: constructing the engine costs nothing,
 * the native library is opened on the first request. Generate and release are serialized on one lock because
 * the native object is not safe to use from several threads.
 *
 * <p>Short Russian utterances are cached in an in-memory LRU cache (96 entries, <= 90 chars) and common companion
 * lines are warmed asynchronously after the model loads so frequent replies start immediately.
 */
public final class LocalTtsEngine implements SpeechEngine {
    private static final int NUM_THREADS = 2;
    private static final int MAX_CACHE_ENTRIES = 96;
    private static final int MAX_CACHE_TEXT_CHARS = 90;
    private static final Pattern ID_TOKEN = Pattern.compile("(?iu)\\b(?:minecraft:)?([a-z0-9]+(?:_[a-z0-9]+)+)\\b");
    private static final List<String> WARMUP_PHRASES_RU = List.of(
            "Иду за тобой!",
            "Уже иду к тебе!",
            "Жду здесь.",
            "Остановился.",
            "Смотрю на тебя.",
            "Смотрю туда.",
            "Понял, сейчас прикину постройку!",
            "Принял, смотрю место для стройки.",
            "Секунду, осмотрюсь и займусь!",
            "Понял, сейчас поищу вокруг.",
            "Сейчас проверю ресурсы и займусь!",
            "Понял, прикидываю рецепт.",
            "Вижу задачу, сейчас вступлю!",
            "Принял, проверяю цель.",
            "Принял, секунду!",
            "Слышу тебя, сейчас подумаю.");

    private final VoiceModel model;
    private final Path dir;
    private final double speed;
    private final Executor executor;
    private final Object lock = new Object();
    private final Map<String, TtsClip> cache = new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, TtsClip> eldest) {
            return size() > MAX_CACHE_ENTRIES;
        }
    };

    private OfflineTts tts;
    private boolean closed;
    private boolean warmupScheduled;

    public LocalTtsEngine(VoiceModel model, Path voiceDir, double speed, Executor executor) {
        this.model = model;
        this.dir = voiceDir;
        this.speed = speed;
        this.executor = executor;
    }

    @Override
    public boolean isReady() {
        synchronized (lock) {
            return !closed && filesPresent();
        }
    }

    @Override
    public CompletableFuture<TtsClip> synthesize(String text) {
        String normalized = normalizeForSpeech(text);
        synchronized (lock) {
            if (closed) {
                return failed("friendai.voice.tts.error.failed");
            }
            if (!filesPresent()) {
                return failed("friendai.voice.tts.error.no_voice");
            }
            if (normalized.length() <= MAX_CACHE_TEXT_CHARS) {
                TtsClip cached = cache.get(normalized);
                if (cached != null) {
                    return CompletableFuture.completedFuture(cached);
                }
            }
        }
        return CompletableFuture.supplyAsync(() -> generate(normalized), executor);
    }

    private TtsClip generate(String normalized) {
        boolean startWarmup = false;
        TtsClip clip;
        synchronized (lock) {
            if (closed) {
                throw uf("friendai.voice.tts.error.failed");
            }
            if (normalized.length() <= MAX_CACHE_TEXT_CHARS) {
                TtsClip cached = cache.get(normalized);
                if (cached != null) {
                    return cached;
                }
            }
            try {
                if (tts == null) {
                    tts = NativeAudioGuard.createClientNative(() -> new OfflineTts(config()));
                    if (!warmupScheduled && isRussian()) {
                        warmupScheduled = true;
                        startWarmup = true;
                    }
                }
                GeneratedAudio audio = tts.generate(normalized, 0, (float) speed);
                clip = new TtsClip(PcmConverter.fromFloat(audio.getSamples()), audio.getSampleRate());
                if (normalized.length() <= MAX_CACHE_TEXT_CHARS) {
                    cache.put(normalized, clip);
                }
            } catch (RuntimeException | LinkageError e) {
                throw e instanceof UserFacingException
                        ? (UserFacingException) e
                        : uf("friendai.voice.tts.error.failed");
            }
        }
        if (startWarmup) {
            scheduleWarmup();
        }
        return clip;
    }

    private void scheduleWarmup() {
        for (String phrase : WARMUP_PHRASES_RU) {
            String key = normalizeForSpeech(phrase);
            executor.execute(() -> {
                synchronized (lock) {
                    if (closed || tts == null || key.length() > MAX_CACHE_TEXT_CHARS || cache.containsKey(key)) {
                        return;
                    }
                    try {
                        GeneratedAudio audio = tts.generate(key, 0, (float) speed);
                        cache.put(key, new TtsClip(PcmConverter.fromFloat(audio.getSamples()), audio.getSampleRate()));
                    } catch (RuntimeException | LinkageError ignored) {
                        // Warmup is best-effort only.
                    }
                }
            });
        }
    }

    private boolean isRussian() {
        String lang = model.language();
        return lang != null && lang.toLowerCase(Locale.ROOT).startsWith("ru");
    }

    private String normalizeForSpeech(String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.strip();
        if (!isRussian() || trimmed.isEmpty()) {
            return trimmed;
        }
        String localized = localizeRegistryIds(trimmed);
        return RussianSpeechNormalizer.normalize(localized);
    }

    private static String localizeRegistryIds(String text) {
        Matcher matcher = ID_TOKEN.matcher(text);
        if (!matcher.find()) {
            return text;
        }
        matcher.reset();
        StringBuilder sb = new StringBuilder(text.length() + 16);
        while (matcher.find()) {
            String path = matcher.group(1).toLowerCase(Locale.ROOT);
            String replacement = lookupLocalizedName(path);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static String lookupLocalizedName(String path) {
        try {
            Identifier id = Identifier.tryParse("minecraft:" + path);
            if (id != null) {
                Item item = BuiltInRegistries.ITEM.getValue(id);
                if (item != null && item != Items.AIR) {
                    String name = I18n.get(item.getDescriptionId());
                    if (name != null && !name.isBlank() && !name.equals(item.getDescriptionId())) {
                        return name;
                    }
                }
                Block block = BuiltInRegistries.BLOCK.getValue(id);
                if (block != null && block != Blocks.AIR) {
                    String name = I18n.get(block.getDescriptionId());
                    if (name != null && !name.isBlank() && !name.equals(block.getDescriptionId())) {
                        return name;
                    }
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Headless environments fall back to plain spaced tokens.
        }
        return path.replace('_', ' ');
    }

    private OfflineTtsConfig config() {
        OfflineTtsVitsModelConfig vits = OfflineTtsVitsModelConfig.builder()
                .setModel(dir.resolve(model.modelFile()).toString())
                .setTokens(dir.resolve(model.tokensFile()).toString())
                .setDataDir(dir.resolve(model.dataDir()).toString())
                .build();
        OfflineTtsModelConfig modelConfig = OfflineTtsModelConfig.builder()
                .setVits(vits)
                .setNumThreads(NUM_THREADS)
                .setDebug(false)
                .setProvider("cpu")
                .build();
        return OfflineTtsConfig.builder().setModel(modelConfig).build();
    }

    private boolean filesPresent() {
        return Files.isRegularFile(dir.resolve(model.modelFile()))
                && Files.isRegularFile(dir.resolve(model.tokensFile()))
                && Files.isDirectory(dir.resolve(model.dataDir()));
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            cache.clear();
            if (tts != null) {
                try {
                    tts.release();
                } catch (RuntimeException | LinkageError ignored) {
                    // Shutting down anyway; a failing native release must not break the client.
                }
                tts = null;
            }
        }
    }

    private static CompletableFuture<TtsClip> failed(String key) {
        return CompletableFuture.failedFuture(uf(key));
    }

    private static UserFacingException uf(String key) {
        return new UserFacingException(UserMessage.of(key));
    }
}
