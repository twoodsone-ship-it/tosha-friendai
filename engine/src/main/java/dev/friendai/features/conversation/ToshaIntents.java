package dev.friendai.features.conversation;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Russian local-intent parser for Tosha 0.506.0-tosha.2 (zero Minecraft dependencies).
 *
 * <p>Covers Phases B–E: vision queries, 3D preview voice controls, mining escort, vein mining, courier unload,
 * tool-durability protection, combat equip/medic/loot rescue, music, jokes, quiet mode, boat/GPS navigation,
 * farm/breeding chores, voice macros, and friend trust/untrust.
 */
public final class ToshaIntents {
    public enum Kind {
        VISION,
        PREVIEW_CONFIRM,
        PREVIEW_NEXT,
        PREVIEW_CANCEL,
        ESCORT_ON,
        ESCORT_OFF,
        MINE_VEIN,
        COURIER_HOME,
        REMEMBER_HOME,
        REMEMBER_PLACE,
        GUIDE_TO_PLACE,
        RESERVE_DURABILITY,
        EQUIP_COMBAT,
        BRING_LOOT,
        MEDIC_OFF,
        MEDIC_ON,
        MUSIC_PLAY,
        MUSIC_DISC,
        MUSIC_STOP,
        JOKE,
        QUIET_ON,
        QUIET_OFF,
        BOAT_GO,
        FARM_WATCH,
        BREED_ANIMALS,
        MACRO_ADD,
        MACRO_DELETE,
        MACRO_LIST,
        TRUST_PLAYER,
        UNTRUST_PLAYER
    }

    public record Match(Kind kind, int count, String target, String body) {
        public Match(Kind kind) {
            this(kind, 0, "", "");
        }

        public Match(Kind kind, String target) {
            this(kind, 0, target == null ? "" : target, "");
        }

        public Match(Kind kind, int count, String target) {
            this(kind, count, target == null ? "" : target, "");
        }
    }

    private static final Pattern NUMBER = Pattern.compile("(?<!\\d)(\\d{1,3})(?!\\d)");

    // Vision queries ("посмотри/зацени/глянь ...", "что это за ...", "видишь ...")
    private static final Pattern VISION = Pattern.compile(
            "(?iuU)(?:^|\\s)(?:(?:посмотр|зацен|глян|погля)\\w*(?:\\s+(?:на\\s+эт\\w*|какой|какая|какое|какие|как|(?:мой|мою|моё|наш|нашу|этот|эту|это)\\s+\\w+|дом\\w*|постройк\\w*|здани\\w*|башн\\w*|мост\\w*|комнат\\w*|что\\s+эт\\w*|сюда|вперёд|вперед))|что\\s+(?:это|там)\\s+за\\s+(?:моб|блок|штук|сущест|построй|дерев|звер|животн|предмет)\\w*|что\\s+(?:это|передо\\s+мной|перед\\s+нами)|видишь\\b|опиши\\s+(?:что|это|экран|постройк))");

    // 3D build preview voice controls
    private static final Pattern PREVIEW_CONFIRM = Pattern.compile(
            "(?iuU)^\\s*(?:да(?:[,!\\s]+строй(?:\\s+здесь|\\s+тут)?)?|строй(?:\\s+здесь|\\s+тут)?|подтвержд\\w*|погнали\\s+строй\\w*|отлично\\s+строй\\w*|согласен)[.!\\s]*$");
    private static final Pattern PREVIEW_NEXT = Pattern.compile(
            "(?iuU)^\\s*(?:друг\\w*\\s+вариант|следующ\\w*(?:\\s+вариант)?|поверн\\w*|разверн\\w*|покажи\\s+друг\\w*(?:\\s+вариант)?|крут\\w*|дальше)[.!\\s]*$");
    private static final Pattern PREVIEW_CANCEL = Pattern.compile(
            "(?iuU)^\\s*(?:отмен\\w*|нет|не\\s+надо|не\\s+строй|убери\\s+(?:превью|голограмм\\w*|черт[её]ж)|стоп)[.!\\s]*$");

    // Negation guard for world commands (after checking preview cancel / medic off / escort off / quiet on)
    private static final Pattern NEGATED_PREFIX = Pattern.compile(
            "(?iuU)(?:^|\\s)не\\s+(?:выкапывай|копай|относи|неси|надевай|одевай|включай|рассказывай|плыви|вези|следи|разводи|запоминай|веди|трогай|делай|доверяй)");

    // Voice macros ("запомни: когда я говорю <X> — <Y>", "если скажу <X>, то <Y>")
    private static final Pattern MACRO_ADD_WHEN = Pattern.compile(
            "(?iuU)^\\s*(?:запомни\\s*[:,-]?\\s*)?(?:когда\\s+(?:я\\s+)?(?:говорю|скажу|пишу)|если\\s+(?:я\\s+)?(?:говорю|скажу))\\s+[«\"']?(.+?)[»\"']?\\s*(?:[—–-]|,\\s*то\\s+|\\s+то\\s+|\\s+делай\\s+|\\s*:\\s*)\\s*(.+?)\\s*$");
    private static final Pattern MACRO_DELETE = Pattern.compile(
            "(?iuU)^\\s*(?:забудь|удали)\\s+(?:правил\\w*|макрос|команд\\w*)\\s+[«\"']?(.+?)[»\"']?[.!\\s]*$");
    private static final Pattern MACRO_LIST = Pattern.compile(
            "(?iuU)(?:какие\\s+(?:правил\\w*|макрос\\w*)\\s+(?:ты\\s+)?знаешь|список\\s+(?:правил|макросов)|мои\\s+(?:правила|макросы))");

    // Escort / mining buddy
    private static final Pattern ESCORT_OFF = Pattern.compile(
            "(?iuU)(?:хватит|перестань|выключи|отключи|не\\s+надо)\\s+(?:освеща\\w*|свети\\w*|режим\\s+шахт[её]р\\w*|эскорт)");
    private static final Pattern ESCORT_ON = Pattern.compile(
            "(?iuU)(?:освещай\\s+(?:за\\s+мной|мне|дорог\\w*|шахт\\w*|путь)|прикрывай\\s+(?:меня|в\\s+шахт\\w*)|режим\\s+шахт[её]р\\w*|пошли\\s+в\\s+шахту\\s+прикрывай|будь\\s+напарник\\w*\\s+в\\s+шахт\\w*)");

    // Medic toggle
    private static final Pattern MEDIC_OFF =
            Pattern.compile("(?iuU)(?:не\\s+лечи\\s+меня|выключи\\s+медик\\w*|не\\s+хиль\\s+меня)");
    private static final Pattern MEDIC_ON =
            Pattern.compile("(?iuU)(?:лечи\\s+меня|включи\\s+медик\\w*|хиль\\s+меня|режим\\s+медик\\w*)");

    // Quiet mode
    private static final Pattern QUIET_ON =
            Pattern.compile("(?iuU)(?:режим\\s+тишин\\w*|помолч\\w*|тише\\b|не\\s+болтай|выключи\\s+болт\\w*)");
    private static final Pattern QUIET_OFF =
            Pattern.compile("(?iuU)(?:можешь\\s+болта\\w*|включи\\s+болт\\w*|хватит\\s+молчать|говори\\s+свободно)");

    // Music
    private static final Pattern MUSIC_STOP = Pattern.compile(
            "(?iuU)(?:выключ\\w*|останов\\w*|хватит|прекрат\\w*)\\s+(?:музык\\w*|гитар\\w*|песн\\w*|пластинк\\w*|трек)");
    private static final Pattern MUSIC_DISC = Pattern.compile(
            "(?iuU)(?:включи|поставь|сыграй|запусти)\\s+(?:пластинк\\w*\\s+|трек\\s+|песн\\w*\\s+)?(pigstep|cat|chirp|mall|stal|strad|wait|ward|blocks|mellohi|otherside|relic|creator|precipice|пигстеп|озерсайд)");
    private static final Pattern MUSIC_PLAY = Pattern.compile(
            "(?iuU)(?:сыграй\\s+на\\s+гитар\\w*|включ\\w*\\s+музык\\w*|поставь\\s+музык\\w*|сыграй\\s+(?:музык\\w*|что-?нибудь|песн\\w*)|давай\\s+музык\\w*)");

    // Jokes
    private static final Pattern JOKE = Pattern.compile(
            "(?iuU)(?:расскаж\\w*|поведа\\w*|давай)\\s+(?:мне\\s+)?(?:шутк\\w*|анекдот\\w*|истори\\w*|байк\\w*)|пошути\\b");

    // Trust / untrust
    private static final Pattern UNTRUST = Pattern.compile(
            "(?iuU)(?:больше\\s+)?не\\s+доверяй\\s+(?:игроку\\s+)?([A-Za-z0-9_]{2,16}|эт\\w*\\s+игроку|ему)?");
    private static final Pattern TRUST = Pattern.compile(
            "(?iuU)(?:это\\s+мой\\s+друг\\s*(?:[,:-]?\\s*([A-Za-z0-9_]{2,16}))?.*доверя|доверяй\\s+(?:игроку\\s+|другу\\s+)?([A-Za-z0-9_]{2,16})|разреши\\s+(?:игроку\\s+|другу\\s+)?([A-Za-z0-9_]{2,16})\\s+команд)");

    // Vein mining
    private static final Pattern MINE_VEIN = Pattern.compile(
            "(?iuU)(?:выкопа|раскопа|добуд|добы|сруби\\s+руду)\\w*\\s+(?:(?:вон|вот)\\s+)?(?:(?:т[оуе]|эт[оуе]|всю|эту|ту)\\s+)?(?:\\d{1,3}\\s+)?(жил\\w*|руд\\w*|желез\\w*|угол\\w*|угля|алмаз\\w*|золот\\w*|мед\\w*|редстоун\\w*|красн\\w*\\s+камен\\w*|лазурит\\w*|изумруд\\w*|кварц\\w*|незерит\\w*|обломк\\w*)");

    // Courier unload & return
    private static final Pattern COURIER_HOME = Pattern.compile(
            "(?iuU)(?:отнес|снес|унес|разгруз|слож)\\w*\\s+(?:(?:мой|весь|всё|все|лишн\\w*|этот)\\s+)?(?:лут|вещ\\w*|руд\\w*|ресурс\\w*|инвентарь|меня|вс[её])\\s+(?:домой|на\\s+базу|в\\s+сундук\\w*)(?:.*вернись)?|(?:разгрузись|сбегай\\s+домой\\s+и\\s+вернись)");

    // Remember home / named place & GPS guide
    private static final Pattern REMEMBER_HOME = Pattern.compile(
            "(?iuU)запомни\\s+(?:тут|здесь|эту\\s+точку|это\\s+место)\\s*(?:как\\s+)?(?:мой\\s+|наш\\s+)?(?:дом\\w*|баз[уаы]|склад)\\b");
    private static final Pattern REMEMBER_PLACE = Pattern.compile(
            "(?iuU)запомни\\s+(?:тут|здесь|это\\s+место)\\s+(?:как\\s+)?([\\p{L}0-9_\\- ]{2,24})[.!\\s]*$");
    private static final Pattern GUIDE_TO_PLACE = Pattern.compile(
            "(?iuU)(?:веди|отведи|проводи|покажи\\s+дорог\\w*|довед\\w*)\\s+(?:меня\\s+)?(?:к|до|на|в)\\s+(?:мой\\s+|наш\\s+)?([\\p{L}0-9_\\- ]{2,28})[.!\\s]*$");

    // Durability & combat equip & loot rescue
    private static final Pattern RESERVE_DURABILITY = Pattern.compile(
            "(?iuU)(?:береги|не\\s+ломай|сохраняй|щади)\\s+(?:свои\\s+|мои\\s+)?(?:инструмент\\w*|кирк\\w*|вещ\\w*|снаряж\\w*)");
    private static final Pattern EQUIP_COMBAT = Pattern.compile(
            "(?iuU)(?:оденься|экипируйся|надевай\\s+брон\\w*|возьми\\s+щит|готовься\\s+к\\s+бою|боевая\\s+готовность)");
    private static final Pattern BRING_LOOT = Pattern.compile(
            "(?iuU)(?:принес|отда|верн)\\w*\\s+(?:мне\\s+)?(?:мои\\s+|мой\\s+|спас[её]нн\\w*\\s+)?(?:вещ\\w*|лут|шмот\\w*|инвентарь|ресурс\\w*)");

    // Boat navigation
    private static final Pattern BOAT_GO = Pattern.compile(
            "(?iuU)(?:вез|плыв|греб)\\w*\\s+(?:меня\\s+)?(?:(домой|на\\s+базу)|на\\s+(север|юг|восток|запад)|к\\s+(деревн\\w*|берег\\w*|остров\\w*|дому))?");

    // Farm & breeding chores
    private static final Pattern FARM_WATCH = Pattern.compile(
            "(?iuU)(?:след\\w*|присмотр\\w*|ухажива\\w*|занима\\w*)\\s+(?:за\\s+)?(?:огород\\w*|ферм\\w*|грядк\\w*|урожа\\w*)");
    private static final Pattern BREED_ANIMALS = Pattern.compile(
            "(?iuU)(?:развод|покорм|размнож)\\w*\\s+(коров\\w*|ов(?:ец|ц\\w*)|кур\\w*|цыпл\\w*|свин\\w*|лошад\\w*|кролик\\w*|животн\\w*)");

    // Splitters for macro bodies
    private static final Pattern MACRO_SPLIT =
            Pattern.compile("(?iuU)\\s*(?:,|;|\\s+и\\s+потом\\s+|\\s+затем\\s+|\\s+потом\\s+|\\s+и\\s+)\\s*");

    private ToshaIntents() {}

    /** Matches a normalized (lowercase) Russian utterance against Tosha v2 intents. */
    public static Optional<Match> match(String rawLower) {
        if (rawLower == null || rawLower.isBlank()) {
            return Optional.empty();
        }
        String l = rawLower.strip().toLowerCase(Locale.ROOT);

        // 1. Voice macros first (body may contain arbitrary commands and commas).
        Matcher macroAdd = MACRO_ADD_WHEN.matcher(l);
        if (macroAdd.matches()) {
            String trigger = cleanPhrase(macroAdd.group(1));
            String body = cleanPhrase(macroAdd.group(2));
            if (trigger.length() >= 2 && body.length() >= 2) {
                return Optional.of(new Match(Kind.MACRO_ADD, 0, trigger, body));
            }
        }
        Matcher macroDel = MACRO_DELETE.matcher(l);
        if (macroDel.matches()) {
            String trigger = cleanPhrase(macroDel.group(1));
            if (!trigger.isEmpty()) {
                return Optional.of(new Match(Kind.MACRO_DELETE, trigger));
            }
        }
        if (MACRO_LIST.matcher(l).find()) {
            return Optional.of(new Match(Kind.MACRO_LIST));
        }

        // 2. Explicit opt-out toggles before negation guard.
        if (ESCORT_OFF.matcher(l).find()) return Optional.of(new Match(Kind.ESCORT_OFF));
        if (MEDIC_OFF.matcher(l).find()) return Optional.of(new Match(Kind.MEDIC_OFF));
        if (QUIET_ON.matcher(l).find()) return Optional.of(new Match(Kind.QUIET_ON));
        if (MUSIC_STOP.matcher(l).find()) return Optional.of(new Match(Kind.MUSIC_STOP));

        // 3. Trust / untrust (explicitly includes "не доверяй").
        if (l.contains("не доверяй")) {
            Matcher u = UNTRUST.matcher(l);
            String target = u.find() && u.group(1) != null ? u.group(1).strip() : "";
            return Optional.of(new Match(Kind.UNTRUST_PLAYER, target));
        }
        Matcher trust = TRUST.matcher(l);
        if (trust.find()) {
            String name = firstNonBlank(trust.group(1), trust.group(2), trust.group(3));
            return Optional.of(new Match(Kind.TRUST_PLAYER, name));
        }

        // 4. Reject other negated action lines so LLM/fallback handles them safely.
        if (NEGATED_PREFIX.matcher(l).find()) {
            return Optional.empty();
        }

        // 5. Vision (checked on client too, before server send).
        if (VISION.matcher(l).find()) {
            return Optional.of(new Match(Kind.VISION, l));
        }

        // 6. On toggles.
        if (ESCORT_ON.matcher(l).find()) return Optional.of(new Match(Kind.ESCORT_ON));
        if (MEDIC_ON.matcher(l).find()) return Optional.of(new Match(Kind.MEDIC_ON));
        if (QUIET_OFF.matcher(l).find()) return Optional.of(new Match(Kind.QUIET_OFF));

        // 7. Music & jokes.
        Matcher disc = MUSIC_DISC.matcher(l);
        if (disc.find()) {
            return Optional.of(new Match(Kind.MUSIC_DISC, normalizeDisc(disc.group(1))));
        }
        if (MUSIC_PLAY.matcher(l).find()) return Optional.of(new Match(Kind.MUSIC_PLAY));
        if (JOKE.matcher(l).find()) return Optional.of(new Match(Kind.JOKE));

        // 8. Survival: vein mine, courier, durability, equip, bring loot.
        Matcher vein = MINE_VEIN.matcher(l);
        if (vein.find()) {
            int count = extractCount(l, 16, 64);
            return Optional.of(new Match(Kind.MINE_VEIN, count, mapOre(vein.group(1))));
        }
        if (COURIER_HOME.matcher(l).find()) {
            return Optional.of(new Match(Kind.COURIER_HOME));
        }
        if (RESERVE_DURABILITY.matcher(l).find()) {
            return Optional.of(new Match(Kind.RESERVE_DURABILITY, 5, ""));
        }
        if (EQUIP_COMBAT.matcher(l).find()) {
            return Optional.of(new Match(Kind.EQUIP_COMBAT));
        }
        if (BRING_LOOT.matcher(l).find()) {
            return Optional.of(new Match(Kind.BRING_LOOT));
        }

        // 9. Places & GPS & Boat.
        if (REMEMBER_HOME.matcher(l).find()) {
            return Optional.of(new Match(Kind.REMEMBER_HOME, "home"));
        }
        Matcher remember = REMEMBER_PLACE.matcher(l);
        if (remember.find()) {
            String name = cleanPhrase(remember.group(1));
            if (!name.isEmpty() && !name.contains("кроват") && !name.contains("постройк") && !name.contains("черт")) {
                return Optional.of(new Match(Kind.REMEMBER_PLACE, name));
            }
        }
        Matcher guide = GUIDE_TO_PLACE.matcher(l);
        if (guide.find()) {
            String dest = cleanPhrase(guide.group(1));
            if (!dest.isEmpty() && !dest.startsWith("мне") && !dest.startsWith("теб")) {
                return Optional.of(new Match(Kind.GUIDE_TO_PLACE, normalizePlaceAlias(dest)));
            }
        }
        Matcher boat = BOAT_GO.matcher(l);
        if (boat.find()) {
            String arg = firstNonBlank(boat.group(1), boat.group(2), boat.group(3));
            return Optional.of(new Match(Kind.BOAT_GO, normalizeBoatTarget(arg)));
        }

        // 10. Base chores.
        if (FARM_WATCH.matcher(l).find()) {
            return Optional.of(new Match(Kind.FARM_WATCH));
        }
        Matcher breed = BREED_ANIMALS.matcher(l);
        if (breed.find()) {
            int pairs = extractCount(l, 2, 8);
            return Optional.of(new Match(Kind.BREED_ANIMALS, pairs, mapAnimal(breed.group(1))));
        }

        return Optional.empty();
    }

    /** Matches short client-side voice replies when a 3D build ghost/base preview is active. */
    public static Optional<Kind> matchPreviewControl(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return Optional.empty();
        }
        String clean = rawText.strip().replaceAll("(?iuU)^\\s*тоша[,\\s!]+", "");
        if (PREVIEW_CONFIRM.matcher(clean).matches()) {
            return Optional.of(Kind.PREVIEW_CONFIRM);
        }
        if (PREVIEW_NEXT.matcher(clean).matches()) {
            return Optional.of(Kind.PREVIEW_NEXT);
        }
        if (PREVIEW_CANCEL.matcher(clean).matches()) {
            return Optional.of(Kind.PREVIEW_CANCEL);
        }
        return Optional.empty();
    }

    /** Splits a voice-macro body into at most 5 ordered sub-commands. */
    public static List<String> splitMacroBody(String body) {
        if (body == null || body.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : MACRO_SPLIT.split(body.strip())) {
            String cleaned = cleanPhrase(part);
            if (!cleaned.isEmpty()) {
                out.add(cleaned);
                if (out.size() >= 5) {
                    break;
                }
            }
        }
        return List.copyOf(out);
    }

    /** True when the utterance asks Tosha to look at the player's screen via multimodal vision. */
    public static boolean isVisionQuery(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return false;
        }
        return VISION.matcher(rawText.strip().toLowerCase(Locale.ROOT)).find();
    }

    private static String cleanPhrase(String text) {
        if (text == null) return "";
        return text.strip()
                .replaceAll("^[«\"'.,:;!—–\\-]+|[»\"'.,:;!—–\\-]+$", "")
                .strip();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.strip();
            }
        }
        return "";
    }

    private static int extractCount(String lower, int fallback, int max) {
        Matcher m = NUMBER.matcher(lower);
        if (m.find()) {
            try {
                return Math.max(1, Math.min(max, Integer.parseInt(m.group(1))));
            } catch (NumberFormatException ignored) {
                // fallback
            }
        }
        return fallback;
    }

    private static String normalizeDisc(String raw) {
        String s = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        if (s.equals("пигстеп")) return "pigstep";
        if (s.equals("озерсайд")) return "otherside";
        return s;
    }

    private static String mapOre(String raw) {
        String s = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        if (s.startsWith("желез")) return "minecraft:iron_ore";
        if (s.startsWith("уг")) return "minecraft:coal_ore";
        if (s.startsWith("алмаз")) return "minecraft:diamond_ore";
        if (s.startsWith("золот")) return "minecraft:gold_ore";
        if (s.startsWith("мед")) return "minecraft:copper_ore";
        if (s.startsWith("редстоун") || s.contains("красн")) return "minecraft:redstone_ore";
        if (s.startsWith("лазурит")) return "minecraft:lapis_ore";
        if (s.startsWith("изумруд")) return "minecraft:emerald_ore";
        if (s.startsWith("кварц")) return "minecraft:nether_quartz_ore";
        if (s.startsWith("незерит") || s.startsWith("обломк")) return "minecraft:ancient_debris";
        return "";
    }

    private static String mapAnimal(String raw) {
        String s = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        if (s.startsWith("коров")) return "minecraft:cow";
        if (s.startsWith("ов")) return "minecraft:sheep";
        if (s.startsWith("кур") || s.startsWith("цыпл")) return "minecraft:chicken";
        if (s.startsWith("свин")) return "minecraft:pig";
        if (s.startsWith("лошад")) return "minecraft:horse";
        if (s.startsWith("кролик")) return "minecraft:rabbit";
        return "minecraft:cow";
    }

    private static String normalizePlaceAlias(String dest) {
        String s = dest.toLowerCase(Locale.ROOT);
        if (s.startsWith("дом") || s.startsWith("баз")) return "home";
        if (s.startsWith("выход")) return "exit";
        return dest;
    }

    private static String normalizeBoatTarget(String arg) {
        if (arg == null || arg.isBlank()) return "cruise";
        String s = arg.toLowerCase(Locale.ROOT);
        if (s.contains("дом") || s.contains("баз")) return "home";
        if (s.startsWith("север")) return "north";
        if (s.startsWith("юг")) return "south";
        if (s.startsWith("восток")) return "east";
        if (s.startsWith("запад")) return "west";
        return arg;
    }
}
