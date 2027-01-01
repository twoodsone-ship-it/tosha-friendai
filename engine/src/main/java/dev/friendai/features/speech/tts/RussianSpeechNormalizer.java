package dev.friendai.features.speech.tts;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Normalizes Russian text before local Piper TTS synthesis so coordinates, dimensions, percentages,
 * integers (-9999..9999) and snake_case tokens sound natural instead of being spelled awkwardly.
 */
public final class RussianSpeechNormalizer {
    private static final Pattern DIMENSIONS = Pattern.compile("(?iu)(?<!\\d)(\\d{1,4})\\s*[xх×*]\\s*(\\d{1,4})(?!\\d)");
    private static final Pattern COORD_X = Pattern.compile("(?iu)(?<![\\p{L}])x\\s*[:=]\\s*(-?\\d{1,4})(?!\\d)");
    private static final Pattern COORD_Y = Pattern.compile("(?iu)(?<![\\p{L}])y\\s*[:=]\\s*(-?\\d{1,4})(?!\\d)");
    private static final Pattern COORD_Z = Pattern.compile("(?iu)(?<![\\p{L}])z\\s*[:=]\\s*(-?\\d{1,4})(?!\\d)");
    private static final Pattern PERCENT = Pattern.compile("(-?\\d{1,4})\\s*%");
    private static final Pattern SIGNED_INT = Pattern.compile("(?<![\\p{L}\\d_.,])([−-])?(\\d{1,4})(?![\\p{L}\\d_.,])");
    private static final Pattern UNDERSCORE_TOKEN =
            Pattern.compile("(?iu)\\b(?:minecraft:)?([a-z0-9]+(?:_[a-z0-9]+)+)\\b");
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s{2,}");

    private static final String[] ONES_M = {
        "ноль",
        "один",
        "два",
        "три",
        "четыре",
        "пять",
        "шесть",
        "семь",
        "восемь",
        "девять",
        "десять",
        "одиннадцать",
        "двенадцать",
        "тринадцать",
        "четырнадцать",
        "пятнадцать",
        "шестнадцать",
        "семнадцать",
        "восемнадцать",
        "девятнадцать"
    };
    private static final String[] ONES_F = {"ноль", "одна", "две"};
    private static final String[] TENS = {
        "", "", "двадцать", "тридцать", "сорок", "пятьдесят", "шестьдесят", "семьдесят", "восемьдесят", "девяносто"
    };
    private static final String[] HUNDREDS = {
        "", "сто", "двести", "триста", "четыреста", "пятьсот", "шестьсот", "семьсот", "восемьсот", "девятьсот"
    };

    private RussianSpeechNormalizer() {}

    public static String normalize(String input) {
        if (input == null || input.isBlank()) {
            return input == null ? "" : input;
        }
        String text = input;

        // 1. Dimensions: "5x5", "5х5", "5×5" -> "пять на пять"
        text = replace(DIMENSIONS, text, m -> {
            int a = Integer.parseInt(m.group(1));
            int b = Integer.parseInt(m.group(2));
            return numberToWords(a) + " на " + numberToWords(b);
        });

        // 2. Named coordinates: "x: -59" -> "икс минус пятьдесят девять"
        text = replace(COORD_X, text, m -> "икс " + numberToWords(Integer.parseInt(m.group(1))));
        text = replace(COORD_Y, text, m -> "игрек " + numberToWords(Integer.parseInt(m.group(1))));
        text = replace(COORD_Z, text, m -> "зет " + numberToWords(Integer.parseInt(m.group(1))));

        // 3. Percentages: "5%" -> "пять процентов"
        text = replace(PERCENT, text, m -> {
            int value = Integer.parseInt(m.group(1));
            return numberToWords(value) + " " + percentWord(Math.abs(value));
        });

        // 4. Standalone integers in -9999..9999
        text = replace(SIGNED_INT, text, m -> {
            String sign = m.group(1);
            int value = Integer.parseInt(m.group(2));
            if (sign != null && value != 0) {
                value = -value;
            }
            return numberToWords(value);
        });

        // 5. Remaining snake_case identifiers (if caller didn't localize them first)
        text = replace(UNDERSCORE_TOKEN, text, m -> m.group(1).replace('_', ' '));

        // 6. Collapse lone '%' signs and duplicate whitespace
        text = text.replace("%", " процентов ");
        return MULTI_SPACE.matcher(text).replaceAll(" ").strip();
    }

    public static String numberToWords(int number) {
        if (number == 0) {
            return "ноль";
        }
        if (number < -9999 || number > 9999) {
            return Integer.toString(number);
        }
        StringBuilder out = new StringBuilder();
        int n = number;
        if (n < 0) {
            out.append("минус ");
            n = -n;
        }
        int thousands = n / 1000;
        int rest = n % 1000;
        if (thousands > 0) {
            if (thousands == 1) {
                out.append(ONES_F[1]).append(" тысяча");
            } else if (thousands == 2) {
                out.append(ONES_F[2]).append(" тысячи");
            } else if (thousands <= 4) {
                out.append(ONES_M[thousands]).append(" тысячи");
            } else {
                out.append(ONES_M[thousands]).append(" тысяч");
            }
            if (rest > 0) {
                out.append(' ');
            }
        }
        int hundreds = rest / 100;
        int tail = rest % 100;
        if (hundreds > 0) {
            out.append(HUNDREDS[hundreds]);
            if (tail > 0) {
                out.append(' ');
            }
        }
        if (tail > 0) {
            if (tail < 20) {
                out.append(ONES_M[tail]);
            } else {
                int tens = tail / 10;
                int ones = tail % 10;
                out.append(TENS[tens]);
                if (ones > 0) {
                    out.append(' ').append(ONES_M[ones]);
                }
            }
        }
        return out.toString();
    }

    private static String percentWord(int abs) {
        int mod100 = abs % 100;
        int mod10 = abs % 10;
        if (mod100 >= 11 && mod100 <= 14) {
            return "процентов";
        }
        if (mod10 == 1) {
            return "процент";
        }
        if (mod10 >= 2 && mod10 <= 4) {
            return "процента";
        }
        return "процентов";
    }

    private interface Replacer {
        String apply(Matcher matcher);
    }

    private static String replace(Pattern pattern, String input, Replacer replacer) {
        Matcher matcher = pattern.matcher(input);
        StringBuilder sb = new StringBuilder(input.length() + 16);
        while (matcher.find()) {
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacer.apply(matcher)));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }
}
