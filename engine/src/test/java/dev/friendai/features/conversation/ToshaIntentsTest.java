package dev.friendai.features.conversation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class ToshaIntentsTest {
    @Test
    void matchesVisionAndPreviewControls() {
        assertEquals(
                ToshaIntents.Kind.VISION,
                ToshaIntents.match("зацени мой домик").orElseThrow().kind());
        assertEquals(
                ToshaIntents.Kind.VISION,
                ToshaIntents.match("что это за моб перед нами?").orElseThrow().kind());
        assertEquals(
                ToshaIntents.Kind.VISION,
                ToshaIntents.match("посмотри на это").orElseThrow().kind());
        assertTrue(ToshaIntents.isVisionQuery("глянь какая крыша получилась"));
        assertFalse(ToshaIntents.isVisionQuery("привет как дела"));

        assertEquals(
                ToshaIntents.Kind.PREVIEW_CONFIRM,
                ToshaIntents.matchPreviewControl("да, строй здесь").orElseThrow());
        assertEquals(
                ToshaIntents.Kind.PREVIEW_NEXT,
                ToshaIntents.matchPreviewControl("покажи другой вариант").orElseThrow());
        assertEquals(
                ToshaIntents.Kind.PREVIEW_CANCEL,
                ToshaIntents.matchPreviewControl("Тоша, отмена").orElseThrow());
        assertTrue(ToshaIntents.matchPreviewControl("привет").isEmpty());
    }

    @Test
    void matchesSurvivalEscortVeinCourierMedicAndLoot() {
        assertEquals(
                ToshaIntents.Kind.ESCORT_ON,
                ToshaIntents.match("освещай за мной").orElseThrow().kind());
        assertEquals(
                ToshaIntents.Kind.ESCORT_ON,
                ToshaIntents.match("режим шахтёра").orElseThrow().kind());
        assertEquals(
                ToshaIntents.Kind.ESCORT_OFF,
                ToshaIntents.match("хватит освещать").orElseThrow().kind());

        ToshaIntents.Match vein = ToshaIntents.match("выкопай вон то железо").orElseThrow();
        assertEquals(ToshaIntents.Kind.MINE_VEIN, vein.kind());
        assertEquals("minecraft:iron_ore", vein.target());
        assertEquals(
                ToshaIntents.Kind.MINE_VEIN,
                ToshaIntents.match("добудь вот эту руду").orElseThrow().kind());

        assertEquals(
                ToshaIntents.Kind.COURIER_HOME,
                ToshaIntents.match("отнеси лут домой и вернись").orElseThrow().kind());
        assertEquals(
                ToshaIntents.Kind.COURIER_HOME,
                ToshaIntents.match("разгрузи вещи на базу").orElseThrow().kind());
        assertEquals(
                ToshaIntents.Kind.RESERVE_DURABILITY,
                ToshaIntents.match("береги инструменты").orElseThrow().kind());
        assertEquals(
                ToshaIntents.Kind.EQUIP_COMBAT,
                ToshaIntents.match("оденься к бою").orElseThrow().kind());
        assertEquals(
                ToshaIntents.Kind.BRING_LOOT,
                ToshaIntents.match("принеси мои вещи").orElseThrow().kind());
        assertEquals(
                ToshaIntents.Kind.MEDIC_OFF,
                ToshaIntents.match("не лечи меня").orElseThrow().kind());
    }

    @Test
    void matchesMusicJokesQuietPlacesBoatChoresTrust() {
        assertEquals(
                ToshaIntents.Kind.MUSIC_PLAY,
                ToshaIntents.match("сыграй на гитаре").orElseThrow().kind());
        ToshaIntents.Match disc = ToshaIntents.match("включи pigstep").orElseThrow();
        assertEquals(ToshaIntents.Kind.MUSIC_DISC, disc.kind());
        assertEquals("pigstep", disc.target());
        assertEquals(
                ToshaIntents.Kind.MUSIC_STOP,
                ToshaIntents.match("выключи музыку").orElseThrow().kind());

        assertEquals(
                ToshaIntents.Kind.JOKE,
                ToshaIntents.match("расскажи шутку").orElseThrow().kind());
        assertEquals(
                ToshaIntents.Kind.QUIET_ON,
                ToshaIntents.match("режим тишины").orElseThrow().kind());
        assertEquals(
                ToshaIntents.Kind.QUIET_OFF,
                ToshaIntents.match("можешь болтать").orElseThrow().kind());

        assertEquals(
                ToshaIntents.Kind.REMEMBER_HOME,
                ToshaIntents.match("запомни тут дом").orElseThrow().kind());
        assertEquals(
                "спавнер",
                ToshaIntents.match("запомни тут спавнер").orElseThrow().target());
        assertEquals(
                "спавнер", ToshaIntents.match("веди к спавнер").orElseThrow().target());
        assertEquals("home", ToshaIntents.match("вези домой").orElseThrow().target());
        assertEquals("north", ToshaIntents.match("плыви на север").orElseThrow().target());

        assertEquals(
                ToshaIntents.Kind.FARM_WATCH,
                ToshaIntents.match("следи за огородом").orElseThrow().kind());
        ToshaIntents.Match breed = ToshaIntents.match("разводи коров").orElseThrow();
        assertEquals(ToshaIntents.Kind.BREED_ANIMALS, breed.kind());
        assertEquals("minecraft:cow", breed.target());

        ToshaIntents.Match trust =
                ToshaIntents.match("это мой друг Alex, ему можно доверять").orElseThrow();
        assertEquals(ToshaIntents.Kind.TRUST_PLAYER, trust.kind());
        assertEquals("alex", trust.target());
        ToshaIntents.Match untrust =
                ToshaIntents.match("больше не доверяй Alex").orElseThrow();
        assertEquals(ToshaIntents.Kind.UNTRUST_PLAYER, untrust.kind());
        assertEquals("alex", untrust.target());
    }

    @Test
    void matchesAndSplitsVoiceMacrosAndRejectsNegationsOrSmallTalk() {
        ToshaIntents.Match add = ToshaIntents.match(
                        "запомни: когда я говорю сбор в шахту — дай 64 факела, дай 16 стейков и дай кирку")
                .orElseThrow();
        assertEquals(ToshaIntents.Kind.MACRO_ADD, add.kind());
        assertEquals("сбор в шахту", add.target());
        assertEquals(List.of("дай 64 факела", "дай 16 стейков", "дай кирку"), ToshaIntents.splitMacroBody(add.body()));

        assertEquals(
                ToshaIntents.Kind.MACRO_DELETE,
                ToshaIntents.match("забудь правило сбор в шахту").orElseThrow().kind());
        assertEquals(
                ToshaIntents.Kind.MACRO_LIST,
                ToshaIntents.match("какие правила знаешь").orElseThrow().kind());

        // Negations & casual chat must NOT trigger world intents
        assertTrue(ToshaIntents.match("не копай железо").isEmpty());
        assertTrue(ToshaIntents.match("не плыви на север").isEmpty());
        assertTrue(ToshaIntents.match("привет, как настроение?").isEmpty());
        assertTrue(ToshaIntents.match("сегодня отличная погода").isEmpty());
        assertTrue(ToshaIntents.match("запомни эту постройку как замок").isEmpty());
    }
}
