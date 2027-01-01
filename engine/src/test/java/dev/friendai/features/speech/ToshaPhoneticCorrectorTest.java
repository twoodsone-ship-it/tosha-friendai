package dev.friendai.features.speech;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ToshaPhoneticCorrectorTest {
    @Test
    void fixesSandHomophoneObservedInRealLogs() {
        assertEquals("Добудь мне песка.", ToshaPhoneticCorrector.correct("Добудь у меня писька."));
        assertEquals("добудь песка", ToshaPhoneticCorrector.correct("добудь писку"));
    }

    @Test
    void fixesPickupAndMinecraftVocabulary() {
        assertEquals("подбери еду.", ToshaPhoneticCorrector.correct("Побери еду."));
        assertEquals("Поставь факел рядом", ToshaPhoneticCorrector.correct("Поставь факил рядом"));
        assertEquals("убей крипера", ToshaPhoneticCorrector.correct("убей крипира"));
        assertEquals("дай алмазную кирку", ToshaPhoneticCorrector.correct("э-э-э. дай алмазку"));
        assertEquals("У меня для тебя вопрос", ToshaPhoneticCorrector.correct("Э-э-э. У меня для тебя вопрос"));
    }

    @Test
    void detectsWakeWordVariantsAndExtractsInlineCommands() {
        assertTrue(ToshaPhoneticCorrector.containsWakeWord("Тошенька, привет", "Тоша"));
        assertTrue(ToshaPhoneticCorrector.containsWakeWord("Эй, антоша поставь факел", "Тоша"));
        assertFalse(ToshaPhoneticCorrector.containsWakeWord("картошка в сундуке", "Тоша"));
        assertEquals("поставь факел", ToshaPhoneticCorrector.extractInlineCommand("Тоша поставь факел", "Тоша"));
        assertEquals("подбери еду", ToshaPhoneticCorrector.extractInlineCommand("Тошенька, побери еду", "Тоша"));
        assertEquals("", ToshaPhoneticCorrector.extractInlineCommand("Тоша", "Тоша"));
    }
}
