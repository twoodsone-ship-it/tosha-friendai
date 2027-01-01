package dev.friendai.agent.turn;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class ToshaActionClaimGuardTest {
    @Test
    void catchesHallucinatedDiamondPickaxeHandover() {
        assertTrue(ToshaActionClaimGuard.looksLikeFalseActionClaim(
                List.of("Так, а ты можешь мне кирку дать алмазную?"), "Да, держи. В твоём инвентаре."));
        assertTrue(ToshaActionClaimGuard.looksLikeFalseActionClaim(
                List.of("построй маленький домик"), "Готово, уже построил дом!"));
    }

    @Test
    void allowsHonestRefusalOrPlainChat() {
        assertFalse(
                ToshaActionClaimGuard.looksLikeFalseActionClaim(List.of("дай мне нитку"), "У меня нет нити с собой."));
        assertFalse(ToshaActionClaimGuard.looksLikeFalseActionClaim(List.of("как дела?"), "Отлично, готов к работе!"));
    }
}
