package dev.friendai.features.speech;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Normalizes Russian speech-recognition transcripts for Minecraft gameplay before routing, logging and LLM input.
 *
 * <p>Handles common child/casual speech stutters, domain homophones observed with local GigaAM v3, and affectionate
 * variants of the companion name "Тоша". Pure Java with no Minecraft dependency.
 */
public final class ToshaPhoneticCorrector {
    private static final Pattern MULTI_SPACES = Pattern.compile("\\s{2,}");
    private static final Pattern LEADING_FILLERS = Pattern.compile(
            "(?iu)^(?:(?:э[-—]?)+|(?:эм+)|(?:ну[-—]?у*)|(?:я[-—]я)|(?:а[-—]а)|(?:м[-—]?м+)|(?:ээ+))(?:[,.:;!?\\s]+)+");
    private static final Pattern STUTTER_REPEAT = Pattern.compile("(?iu)\\b(я|ты|мы|дай|иди|а|ну)-\\1\\b");

    private record Rule(Pattern pattern, String replacement) {}

    private static final List<Rule> RULES = List.of(
            // Common GigaAM misrecognition of "песка" ("добудь мне песка" -> "добудь у меня писька").
            rule("(?iu)(?<![\\p{L}])у\\s+меня\\s+(?:письк[аиуеы]|писк[аиуеы])(?![\\p{L}])", "мне песка"),
            rule("(?iu)(?<![\\p{L}])(?:письк[аиуеы]|писк[аиуеы])(?![\\p{L}])", "песка"),
            rule("(?iu)(?<![\\p{L}])песокъ(?![\\p{L}])", "песок"),
            // Pickup / eat / mine verbs frequently clipped in fast speech.
            rule("(?iu)(?<![\\p{L}])побери(?![\\p{L}])", "подбери"),
            rule("(?iu)(?<![\\p{L}])подбири(?![\\p{L}])", "подбери"),
            rule("(?iu)(?<![\\p{L}])забири(?![\\p{L}])", "забери"),
            rule("(?iu)(?<![\\p{L}])поднемись(?![\\p{L}])", "поднимись"),
            rule("(?iu)(?<![\\p{L}])пайдем(?![\\p{L}])", "пойдём"),
            rule("(?iu)(?<![\\p{L}])срубы(?![\\p{L}])", "сруби"),
            // Minecraft items & mobs.
            rule("(?iu)(?<![\\p{L}])факилы(?![\\p{L}])", "факелы"),
            rule("(?iu)(?<![\\p{L}])факилов(?![\\p{L}])", "факелов"),
            rule("(?iu)(?<![\\p{L}])факил(?![\\p{L}])", "факел"),
            rule("(?iu)(?<![\\p{L}])крипира(?![\\p{L}])", "крипера"),
            rule("(?iu)(?<![\\p{L}])крипиры(?![\\p{L}])", "криперы"),
            rule("(?iu)(?<![\\p{L}])крипиров(?![\\p{L}])", "криперов"),
            rule("(?iu)(?<![\\p{L}])крипир(?![\\p{L}])", "крипер"),
            rule("(?iu)(?<![\\p{L}])скелитона(?![\\p{L}])", "скелета"),
            rule("(?iu)(?<![\\p{L}])скелитонов(?![\\p{L}])", "скелетов"),
            rule("(?iu)(?<![\\p{L}])скелитон(?![\\p{L}])", "скелет"),
            rule("(?iu)(?<![\\p{L}])эндермэна(?![\\p{L}])", "эндермена"),
            rule("(?iu)(?<![\\p{L}])эндермэн(?![\\p{L}])", "эндермен"),
            rule("(?iu)(?<![\\p{L}])кирачку(?![\\p{L}])", "кирку"),
            rule("(?iu)(?<![\\p{L}])кирочку(?![\\p{L}])", "кирку"),
            rule("(?iu)(?<![\\p{L}])алмазку(?![\\p{L}])", "алмазную кирку"),
            rule("(?iu)(?<![\\p{L}])алмазный\\s+кирк[ау](?![\\p{L}])", "алмазную кирку"),
            rule("(?iu)(?<![\\p{L}])лопатку(?![\\p{L}])", "лопату"),
            rule("(?iu)(?<![\\p{L}])топорик(?![\\p{L}])", "топор"),
            rule("(?iu)(?<![\\p{L}])мечик(?![\\p{L}])", "меч"),
            rule("(?iu)(?<![\\p{L}])добычу\\s+пауков(?![\\p{L}])", "добудь пауков"),
            rule("(?iu)(?<![\\p{L}])булыжничек(?![\\p{L}])", "булыжник"),
            rule("(?iu)(?<![\\p{L}])булыги(?![\\p{L}])", "булыжника"),
            rule("(?iu)(?<![\\p{L}])верстачок(?![\\p{L}])", "верстак"),
            rule("(?iu)(?<![\\p{L}])сундучок(?![\\p{L}])", "сундук"),
            // Common colloquial name forms spoken by kids.
            rule("(?iu)^(?:тошенька|тошка|антоша|тош)(?=[,\\s!?:]|$)", "Тоша"));

    private static final Pattern WAKE_PREFIX = Pattern.compile("(?iu)^(?:тоша|тошенька|тошка|антоша|тош)[,\\s!?:]+");

    private ToshaPhoneticCorrector() {}

    /** Cleans stutters, filler prefixes and known Russian Minecraft STT homophones. */
    public static String correct(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String text = raw.strip();
        // Repeatedly trim filler sounds like "э-э-э. эм " at the beginning of an utterance.
        String prev;
        do {
            prev = text;
            text = LEADING_FILLERS.matcher(text).replaceFirst("").strip();
        } while (!text.equals(prev));
        if (text.isEmpty()) {
            return "";
        }
        text = STUTTER_REPEAT.matcher(text).replaceAll("$1");
        for (Rule rule : RULES) {
            text = rule.pattern.matcher(text).replaceAll(rule.replacement);
        }
        // Only apply "писька" substitution in case a standalone word leaked without trailing vowel forms.
        text = MULTI_SPACES.matcher(text).replaceAll(" ").strip();
        return text;
    }

    /** Strips a leading Russian companion wake name ("Тоша,", "Тошенька", "Антоша", "Тош") if followed by text. */
    public static String stripWakeName(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String stripped = WAKE_PREFIX.matcher(text.strip()).replaceFirst("").strip();
        return stripped.isEmpty() ? "" : stripped;
    }

    /** True when the utterance contains "тоша" or a common Russian variant as a whole word. */
    public static boolean containsWakeWord(String text, String configuredPhrase) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (configuredPhrase != null && !configuredPhrase.isBlank()) {
            String target = configuredPhrase.strip().toLowerCase(Locale.ROOT);
            if (!target.equals("тоша") && containsWord(lower, target)) {
                return true;
            }
        }
        return containsWord(lower, "тоша")
                || containsWord(lower, "тош")
                || containsWord(lower, "тошенька")
                || containsWord(lower, "тошка")
                || containsWord(lower, "антоша");
    }

    /**
     * Extracts text spoken immediately after the wake word in one breath, e.g. "Тоша поставь факел" -> "поставь факел".
     * Returns empty string when only the wake name was spoken.
     */
    public static String extractInlineCommand(String text, String configuredPhrase) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String cleaned = correct(text);
        if (cleaned.isEmpty()) {
            return "";
        }
        String lower = cleaned.toLowerCase(Locale.ROOT);
        String[] candidates = configuredPhrase != null && !configuredPhrase.isBlank()
                ? new String[] {
                    configuredPhrase.strip().toLowerCase(Locale.ROOT), "тошенька", "антоша", "тошка", "тоша", "тош"
                }
                : new String[] {"тошенька", "антоша", "тошка", "тоша", "тош"};
        for (String name : candidates) {
            if (name.isEmpty()) continue;
            Pattern p = Pattern.compile(
                    "(?iu)(?<![\\p{L}\\p{N}_])" + Pattern.quote(name) + "(?![\\p{L}\\p{N}_])[,\\s.!?:]*");
            var matcher = p.matcher(cleaned);
            if (matcher.find()) {
                String tail = cleaned.substring(matcher.end()).strip();
                if (!tail.isEmpty() && tail.length() >= 3) {
                    return correct(tail);
                }
                return "";
            }
        }
        return lower.equals("тоша") ? "" : "";
    }

    private static boolean containsWord(String lower, String word) {
        Pattern p = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}_])" + Pattern.quote(word) + "(?![\\p{L}\\p{N}_])");
        return p.matcher(lower).find();
    }

    private static Rule rule(String regex, String replacement) {
        return new Rule(Pattern.compile(regex), replacement);
    }
}
