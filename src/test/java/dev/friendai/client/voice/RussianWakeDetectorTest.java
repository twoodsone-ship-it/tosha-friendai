package dev.friendai.client.voice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class RussianWakeDetectorTest {
    @Test
    void detectsToshaAndExtractsInlineCommand() throws Exception {
        AtomicReference<String> transcript = new AtomicReference<>("Тошенька, поставь факел");
        SpeechToText fake = new SpeechToText() {
            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public CompletableFuture<String> transcribe(float[] samples16k, String language) {
                return CompletableFuture.completedFuture(transcript.get());
            }
        };
        try (RussianWakeDetector detector = new RussianWakeDetector(() -> fake, "Тоша")) {
            float[] loud = new float[16_000];
            Arrays.fill(loud, 0.2f);
            detector.hit(loud);
            boolean hit = false;
            for (int i = 0; i < 40 && !hit; i++) {
                Thread.sleep(25);
                hit = detector.hit(new float[0]);
            }
            assertTrue(hit, "expected wake hit on 'Тошенька'");
            assertEquals(Optional.of("поставь факел"), detector.takeInlineCommand());
            assertEquals(Optional.empty(), detector.takeInlineCommand());
        }
    }

    @Test
    void ignoresNonWakeWordsAndHandlesDynamicRecognizerSwap() throws Exception {
        AtomicReference<String> transcript = new AtomicReference<>("картошка");
        SpeechToText fake = new SpeechToText() {
            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public CompletableFuture<String> transcribe(float[] samples16k, String language) {
                return CompletableFuture.completedFuture(transcript.get());
            }
        };
        AtomicReference<SpeechToText> current = new AtomicReference<>(fake);
        try (RussianWakeDetector detector = new RussianWakeDetector(current::get, "Тоша")) {
            float[] loud = new float[16_000];
            Arrays.fill(loud, 0.2f);
            detector.hit(loud);
            Thread.sleep(200);
            assertFalse(detector.hit(new float[0]));
        }
    }
}
