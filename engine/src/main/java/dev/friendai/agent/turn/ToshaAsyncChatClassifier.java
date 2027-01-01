package dev.friendai.agent.turn;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Lightweight classifier supporting the dual-model non-blocking voice pipeline:
 * <ul>
 *   <li>Immediate Russian voice acknowledgements before a heavy command/planner request starts.</li>
 *   <li>Fast-chat sidetrack detection when a player talks while a heavy command is still loading.</li>
 *   <li>Stop/cancel detection that cuts through an in-flight command load immediately.</li>
 * </ul>
 */
public final class ToshaAsyncChatClassifier {
    private static final Pattern STOP_PATTERN = Pattern.compile(
            "(?iu)^\\s*(?:тоша[,\\s!]+)?(?:стоп|стой\\s+на\\s+месте|отмена|отмени|хватит|прекрати|остановись|замри|не\\s+надо|stop|cancel)[.!\\s]*$");

    private static final Pattern HEAVY_BUILD = Pattern.compile(
            "(?iuU)(?:постро|строй|башн|домик|дом\\s+\\d|ферм|базу|база|склад|стену|мост|обустрой|интерьер|комнат|план|спланируй)");
    private static final Pattern HEAVY_GATHER = Pattern.compile(
            "(?iuU)(?:добуд|накопа|сруби|руби|собери|раскопа|выкопа|копай|шахт|найди\\s+(?:алмаз|желез|угол|дерев|руд|еду|песок|песк))");
    private static final Pattern HEAVY_CRAFT =
            Pattern.compile("(?iu)(?:скрафт|переплав|приготов|пожарь|свари|зачар|купи|продай|обменя|бартер)");
    private static final Pattern HEAVY_COMBAT =
            Pattern.compile("(?iu)(?:убей|атакуй|сразис|защити|рейд|дракон|визер|охран)");

    private static final Pattern ACTION_VERB = Pattern.compile(
            "(?iu)(?<![\\p{L}])(?:дай|подари|скинь|брось|кинь|передай|отдай|построй|строй|выкопай|раскопай|копай|добудь|сруби|руби|сломай|поставь|убей|атакуй|скрафти|переплавь|приготовь|посади|собери|подбери|забери|принеси|достань|найди|положи|сложи|следуй|иди|подойди|беги|прыгни|сядь|встань|садись|плыви|отведи|отнеси|спланируй|почини|зачаруй|купи|продай|обменяй|освети|поешь|съешь|поспи|build|mine|chop|craft|kill|attack|give|bring|go|follow|fetch|place|dig)(?![\\p{L}])");

    private static final Pattern CONVERSATION_OPENERS = Pattern.compile(
            "(?iu)(?:привет|здравствуй|как\\s+дела|что\\s+ты\\s+делаешь|чем\\s+занят|ты\\s+тут|ты\\s+здесь|слышишь|алло|ау|спасибо|благодарю|пока|спокойной|добр(?:ое|ый)|как\\s+тебя|кто\\s+ты|расскажи|пошути|шутку|почему|зачем|что\\s+такое|как\\s+думаешь|сколько|когда|где\\s+ты|классно|круто|молодец|умница|ого|вау|ну\\s+как|скоро\\s+там|готов|получается)");

    private static final List<String> BUILD_ACKS =
            List.of("Понял, сейчас прикину постройку!", "Принял, смотрю место для стройки.");
    private static final List<String> GATHER_ACKS =
            List.of("Секунду, осмотрюсь и займусь!", "Понял, сейчас поищу вокруг.");
    private static final List<String> CRAFT_ACKS =
            List.of("Сейчас проверю ресурсы и займусь!", "Понял, прикидываю рецепт.");
    private static final List<String> COMBAT_ACKS = List.of("Вижу задачу, сейчас вступлю!", "Принял, проверяю цель.");
    private static final List<String> GENERIC_ACKS = List.of("Принял, секунду!", "Слышу тебя, сейчас подумаю.");

    private ToshaAsyncChatClassifier() {}

    /** True when the player explicitly asks to stop or cancel right now. */
    public static boolean isStopCommand(String text) {
        return text != null && STOP_PATTERN.matcher(text.strip()).matches();
    }

    /**
     * True when the line is pure conversation, greeting, reassurance or status check that should be answered
     * immediately on the fast chat model in parallel with any running heavy command load.
     */
    public static boolean isSidetrackChat(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String trimmed = text.strip();
        if (isStopCommand(trimmed)) {
            return false;
        }
        if (ACTION_VERB.matcher(trimmed).find()) {
            return false;
        }
        if (trimmed.endsWith("?") || CONVERSATION_OPENERS.matcher(trimmed).find()) {
            return true;
        }
        // Short conversational reactions without action verbs ("да", "ага", "круто", "ладно", "ок") stay fast.
        String[] words = trimmed.split("\\s+");
        return words.length <= 4;
    }

    /** True when the line is a complex world action likely to take multiple seconds on the work/planner model. */
    public static boolean isHeavyAction(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        return HEAVY_BUILD.matcher(lower).find()
                || HEAVY_GATHER.matcher(lower).find()
                || HEAVY_CRAFT.matcher(lower).find()
                || HEAVY_COMBAT.matcher(lower).find()
                || ACTION_VERB.matcher(lower).find();
    }

    /** Picks a short, natural Russian acknowledgement matched to the player's command category. */
    public static String instantAckFor(String text, int seed) {
        List<String> pool;
        if (text != null && HEAVY_BUILD.matcher(text).find()) {
            pool = BUILD_ACKS;
        } else if (text != null && HEAVY_COMBAT.matcher(text).find()) {
            pool = COMBAT_ACKS;
        } else if (text != null && HEAVY_CRAFT.matcher(text).find()) {
            pool = CRAFT_ACKS;
        } else if (text != null && HEAVY_GATHER.matcher(text).find()) {
            pool = GATHER_ACKS;
        } else {
            pool = GENERIC_ACKS;
        }
        int index = Math.floorMod(seed, pool.size());
        return pool.get(index);
    }
}
