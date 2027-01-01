package dev.friendai.client.voice;

import dev.friendai.features.speech.ToshaPhoneticCorrector;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Bounded, local-STT wake detector for the Russian companion name "Тоша" (and variants like "Тош", "Тошенька",
 * "Антоша"). Uses the already-installed local {@code gigaam-v3} recognizer dynamically so settings reloads never leave
 * a closed recognizer reference, and extracts inline commands spoken in the same breath ("Тоша поставь факел").
 */
public final class RussianWakeDetector implements WakeWordHandler.Detector {
    private static final int SAMPLE_RATE = 16_000;
    private static final int WINDOW_SAMPLES = SAMPLE_RATE * 3;
    private static final long MIN_ATTEMPT_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long TIMEOUT_MILLIS = 4_000;
    private static final float SPEECH_LEVEL = 0.02f;

    private final Supplier<SpeechToText> recognizers;
    private final String phrase;
    private final float[] rolling = new float[WINDOW_SAMPLES];
    private final Object lock = new Object();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "friendai-russian-wake");
        thread.setDaemon(true);
        return thread;
    });
    private int next;
    private int size;
    private long samplesSinceAttempt;
    private long lastAttemptNanos;
    private boolean speechSeen;
    private boolean hit;
    private String inlineCommand;
    private boolean closed;
    private long generation;
    private CompletableFuture<String> pending;

    public RussianWakeDetector(SpeechToText recognizer) {
        this(() -> recognizer, "Тоша");
    }

    public RussianWakeDetector(Supplier<SpeechToText> recognizers) {
        this(recognizers, "Тоша");
    }

    public RussianWakeDetector(Supplier<SpeechToText> recognizers, String phrase) {
        this.recognizers = Objects.requireNonNull(recognizers);
        this.phrase = phrase == null || phrase.isBlank() ? "Тоша" : phrase.strip();
    }

    @Override
    public boolean hit(float[] samples16k) {
        if (samples16k == null || samples16k.length == 0) {
            return takeHit();
        }
        float[] decode = null;
        long requestGeneration = 0;
        long now = System.nanoTime();
        synchronized (lock) {
            if (closed) {
                return false;
            }
            boolean speech = isSpeech(samples16k);
            speechSeen |= speech;
            for (float sample : samples16k) {
                rolling[next] = Float.isFinite(sample) ? sample : 0f;
                next = (next + 1) % WINDOW_SAMPLES;
                size = Math.min(size + 1, WINDOW_SAMPLES);
            }
            samplesSinceAttempt += samples16k.length;
            if (speechSeen
                    && speech
                    && size >= SAMPLE_RATE
                    && samplesSinceAttempt >= SAMPLE_RATE
                    && (lastAttemptNanos == 0 || now - lastAttemptNanos >= MIN_ATTEMPT_NANOS)
                    && pending == null) {
                decode = snapshot();
                samplesSinceAttempt = 0;
                lastAttemptNanos = now;
                speechSeen = false;
                requestGeneration = ++generation;
                pending = new CompletableFuture<>();
            }
        }
        if (decode != null) {
            submit(decode, requestGeneration);
        }
        return takeHit();
    }

    @Override
    public Optional<String> takeInlineCommand() {
        synchronized (lock) {
            if (closed || inlineCommand == null || inlineCommand.isBlank()) {
                return Optional.empty();
            }
            String result = inlineCommand;
            inlineCommand = null;
            return Optional.of(result);
        }
    }

    private void submit(float[] samples, long requestGeneration) {
        worker.execute(() -> {
            CompletableFuture<String> future;
            try {
                // Settings may have closed the previously loaded local model while a menu was open.
                SpeechToText recognizer = recognizers.get();
                if (recognizer == null || !recognizer.isReady()) {
                    complete(requestGeneration, null);
                    return;
                }
                future = recognizer.transcribe(samples, "ru");
                if (future == null) {
                    complete(requestGeneration, null);
                    return;
                }
            } catch (RuntimeException ignored) {
                complete(requestGeneration, null);
                return;
            }
            synchronized (lock) {
                if (closed || requestGeneration != generation) {
                    future.cancel(true);
                    return;
                }
                pending = future;
            }
            worker.schedule(() -> timeout(requestGeneration), TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            future.whenComplete((text, error) -> complete(requestGeneration, error == null ? text : null));
        });
    }

    private void timeout(long requestGeneration) {
        CompletableFuture<String> expired = null;
        synchronized (lock) {
            if (!closed && requestGeneration == generation && pending != null) {
                expired = pending;
                pending = null;
                generation++;
            }
        }
        if (expired != null) {
            expired.cancel(true);
        }
    }

    private static final java.util.regex.Pattern SECONDARY_WAKE =
            java.util.regex.Pattern.compile("(?iuU)(?:^|\\s)(соня|сонь|сонечка|ребята)(?=[,\\s!?.]|$)[,\\s!]*(.*)$");

    private void complete(long requestGeneration, String text) {
        synchronized (lock) {
            if (closed || requestGeneration != generation) {
                return;
            }
            pending = null;
            if (text != null && ToshaPhoneticCorrector.containsWakeWord(text, phrase)) {
                hit = true;
                String inline = ToshaPhoneticCorrector.extractInlineCommand(text, phrase);
                inlineCommand = inline.isEmpty() ? null : inline;
                clearWindow();
            } else if (text != null) {
                java.util.regex.Matcher m = SECONDARY_WAKE.matcher(text.strip());
                if (m.find()) {
                    hit = true;
                    String addr = m.group(1).toLowerCase(java.util.Locale.ROOT).startsWith("сон") ? "Соня" : "ребята";
                    String tail = m.group(2) == null ? "" : m.group(2).strip();
                    inlineCommand = tail.isEmpty() ? null : addr + " " + tail;
                    clearWindow();
                }
            }
        }
    }

    private boolean takeHit() {
        synchronized (lock) {
            boolean result = !closed && hit;
            hit = false;
            return result;
        }
    }

    private float[] snapshot() {
        float[] copy = new float[size];
        int start = (next - size + WINDOW_SAMPLES) % WINDOW_SAMPLES;
        for (int i = 0; i < size; i++) {
            copy[i] = rolling[(start + i) % WINDOW_SAMPLES];
        }
        return copy;
    }

    private static boolean isSpeech(float[] samples) {
        double sum = 0;
        for (float sample : samples) {
            if (Float.isFinite(sample)) {
                sum += (double) sample * sample;
            }
        }
        return Math.sqrt(sum / samples.length) >= SPEECH_LEVEL;
    }

    private void clearWindow() {
        next = 0;
        size = 0;
        samplesSinceAttempt = 0;
        speechSeen = false;
    }

    @Override
    public void close() {
        CompletableFuture<String> cancel;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            hit = false;
            inlineCommand = null;
            generation++;
            cancel = pending;
            pending = null;
            clearWindow();
        }
        if (cancel != null) {
            cancel.cancel(true);
        }
        worker.shutdownNow();
    }
}
