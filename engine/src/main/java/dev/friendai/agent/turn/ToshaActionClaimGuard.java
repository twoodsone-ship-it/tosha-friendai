package dev.friendai.agent.turn;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Detects hallucinated physical-action completion claims in Russian (for example, "Да, держи. В твоём инвентаре."
 * when the model never invoked {@code give_items} or any other tool during the turn).
 */
public final class ToshaActionClaimGuard {
    private static final Pattern PLAYER_ACTION_REQUEST = Pattern.compile(
            "(?iu)(?:дай|дать|дашь|подари|скинь|брось|кинь|передай|отдай|скрафти|построй|выкопай|добудь|сруби|поставь|убей)");

    private static final Pattern CLAIMED_DELIVERY_OR_ACTION = Pattern.compile(
            "(?iu)(?:(?<![\\p{L}])(?:держи|вот\\s+держи|забирай|выдал|передал|положил\\s+тебе|кинул\\s+тебе|бросил\\s+тебе|скрафтил\\s+тебе|уже\\s+построил|уже\\s+сломал|уже\\s+срубил|уже\\s+добыл)(?![\\p{L}])"
                    + "|в\\s+тво(?:ём|ем)\\s+инвентаре"
                    + "|дал\\s+тебе"
                    + "|уже\\s+в\\s+твоих\\s+руках)");

    private static final Pattern HONEST_REFUSAL = Pattern.compile(
            "(?iu)(?:нет\\s+с\\s+собой|у\\s+меня\\s+нет|не\\s+могу|не\\s+хватает|нужно\\s+сначала|не\\s+нашёл|не\\s+нашел|попробуй|не\\s+получилось)");

    public static final String RETRY_INSTRUCTION =
            "You told the player that you already gave an item or completed a physical action, "
                    + "but you did not call any tool in this turn. Call the actual required tool now "
                    + "(for example give_items, create_item, build_structure, fell_tree, mine_blocks or attack), "
                    + "or reply honestly in Russian that you do not have the item / cannot do it right now.";

    public static final String HONEST_FALLBACK_RU =
            "Погоди, я пока не смог выполнить это действие по-настоящему. Повтори просьбу точнее или открой меню Быстрых действий.";

    private ToshaActionClaimGuard() {}

    /**
     * Returns true when the assistant claims an item delivery or world modification in Russian even though zero tools
     * executed in the turn.
     */
    public static boolean looksLikeFalseActionClaim(List<String> playerTexts, String assistantReply) {
        if (assistantReply == null || assistantReply.isBlank() || playerTexts == null || playerTexts.isEmpty()) {
            return false;
        }
        String combinedPlayer = String.join(" ", playerTexts);
        if (!PLAYER_ACTION_REQUEST.matcher(combinedPlayer).find()) {
            return false;
        }
        if (HONEST_REFUSAL.matcher(assistantReply).find()) {
            return false;
        }
        return CLAIMED_DELIVERY_OR_ACTION.matcher(assistantReply).find();
    }
}
