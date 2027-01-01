package dev.friendai.agent.turn;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ToshaAsyncChatClassifierTest {
    @Test
    void recognizesStopAndSidetrackChat() {
        assertTrue(ToshaAsyncChatClassifier.isStopCommand("стоп"));
        assertTrue(ToshaAsyncChatClassifier.isStopCommand("Тоша, отмена!"));
        assertTrue(ToshaAsyncChatClassifier.isSidetrackChat("ты тут?"));
        assertTrue(ToshaAsyncChatClassifier.isSidetrackChat("как у тебя дела?"));
        assertTrue(ToshaAsyncChatClassifier.isSidetrackChat("скоро там?"));
        assertFalse(ToshaAsyncChatClassifier.isSidetrackChat("построй большой дом с фермой"));
        assertTrue(ToshaAsyncChatClassifier.isHeavyAction("построй большой дом с фермой"));
        assertTrue(ToshaAsyncChatClassifier.isHeavyAction("сруби ёлочку рядом"));
    }

    @Test
    void picksNaturalRussianAcknowledgement() {
        assertTrue(ToshaAsyncChatClassifier.instantAckFor("построй дом", 0).contains("постройку"));
        assertTrue(ToshaAsyncChatClassifier.instantAckFor("ищи рядом железо, копай шахту", 0)
                        .contains("осмотрюсь")
                || ToshaAsyncChatClassifier.instantAckFor("ищи рядом железо, копай шахту", 0)
                        .contains("поищу"));
        assertTrue(ToshaAsyncChatClassifier.instantAckFor("убей пауков", 0).contains("цель")
                || ToshaAsyncChatClassifier.instantAckFor("убей пауков", 0).contains("вступлю"));
    }
}
