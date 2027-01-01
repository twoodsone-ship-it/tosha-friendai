package dev.friendai.features.speech.tts;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class RussianSpeechNormalizerTest {
    @Test
    void convertsNegativeAndPositiveIntegers() {
        assertEquals("высота минус пятьдесят девять", RussianSpeechNormalizer.normalize("высота -59"));
        assertEquals("ноль", RussianSpeechNormalizer.normalize("0"));
        assertEquals("семнадцать", RussianSpeechNormalizer.normalize("17"));
        assertEquals("сто двадцать три", RussianSpeechNormalizer.normalize("123"));
        assertEquals("одна тысяча двести тридцать четыре", RussianSpeechNormalizer.normalize("1234"));
        assertEquals("две тысячи пять", RussianSpeechNormalizer.normalize("2005"));
    }

    @Test
    void convertsDimensionsCoordinatesAndPercents() {
        assertEquals("домик пять на пять", RussianSpeechNormalizer.normalize("домик 5x5"));
        assertEquals("комната шесть на четыре", RussianSpeechNormalizer.normalize("комната 6х4"));
        assertEquals("яма восемь на десять", RussianSpeechNormalizer.normalize("яма 8×10"));
        assertEquals(
                "икс минус двенадцать, игрек шестьдесят четыре, зет сто",
                RussianSpeechNormalizer.normalize("x: -12, y: 64, z: 100"));
        assertEquals("прочность пять процентов", RussianSpeechNormalizer.normalize("прочность 5%"));
        assertEquals("заряд один процент", RussianSpeechNormalizer.normalize("заряд 1%"));
        assertEquals("готово на двадцать три процента", RussianSpeechNormalizer.normalize("готово на 23%"));
    }

    @Test
    void cleansSnakeCaseAndOutOfRangeValues() {
        assertEquals("нашёл oak log", RussianSpeechNormalizer.normalize("нашёл minecraft:oak_log"));
        assertEquals("координаты 15000", RussianSpeechNormalizer.normalize("координаты 15000"));
        assertEquals("Привет, друг!", RussianSpeechNormalizer.normalize("Привет, друг!"));
    }
}
