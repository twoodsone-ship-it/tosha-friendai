package dev.friendai.server.agent.chat.tosha;

import com.google.gson.JsonObject;
import dev.friendai.agent.llm.model.ToolCall;
import dev.friendai.entity.CompanionEntity;
import dev.friendai.execution.tool.AccessLevel;
import dev.friendai.execution.tool.Caller;
import dev.friendai.execution.tool.ToolResult;
import dev.friendai.foundation.companion.CompanionId;
import dev.friendai.foundation.conversation.Audience;
import dev.friendai.foundation.diagnostics.LogKind;
import dev.friendai.server.agent.chat.tosha.ToshaBedStore.SavedBed;
import dev.friendai.server.runtime.ServerRuntime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CakeBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Tier-0 fast Russian command router (&lt; 50 ms, zero LLM cost, zero voice hang).
 *
 * <p>Handles natural, order-independent Russian phrasing, crosshair raycast targets ("сюда", "вот эту ёлочку",
 * "вон тех пауков"), honest survival vs. creative item delivery, smart pickup with filler cleanup, instant cake/food
 * eating, remembered personal bed roleplay, quick structures, excavation, navigation and stop/status controls.
 */
public final class ToshaLocalRouter {
    private static final double RAYCAST_RANGE = 28.0;

    private static final Pattern MULTI_SPACE = Pattern.compile("\\s{2,}");
    private static final Pattern NUMBER_PATTERN = Pattern.compile("(?<!\\d)(\\d{1,3})(?!\\d)");
    private static final Pattern SIZE_2D = Pattern.compile("(\\d{1,2})\\s*[xх×*]\\s*(\\d{1,2})");
    private static final Pattern EXCAVATE_COORDS = Pattern.compile(
            "(?iuU)(?:выкопа|раскопа)\\w*\\s+(?:яму\\s+|область\\s+|коробку\\s+)?от\\s+(-?\\d{1,7})[\\s,]+(-?\\d{1,7})[\\s,]+(-?\\d{1,7})\\s+до\\s+(-?\\d{1,7})[\\s,]+(-?\\d{1,7})[\\s,]+(-?\\d{1,7})");

    private static final Set<Item> LOW_VALUE_FILLERS = Set.of(
            Items.DIRT,
            Items.COBBLESTONE,
            Items.GRAVEL,
            Items.NETHERRACK,
            Items.ANDESITE,
            Items.DIORITE,
            Items.GRANITE,
            Items.SAND,
            Items.COBBLED_DEEPSLATE,
            Items.TUFF);

    private static final List<ItemAlias> ITEM_ALIASES = buildItemAliases();
    private static final Map<String, String> MOB_ALIASES = buildMobAliases();
    private static final Map<String, String> WOOD_ALIASES = buildWoodAliases();

    private record ItemAlias(Pattern stem, String itemId, String displayRu) {}

    private ToshaLocalRouter() {}

    /**
     * Attempts to handle an owner order locally in &lt; 50 ms. Returns true when handled (chat &amp; TTS feedback
     * already sent), or false to let the dual-model LLM pipeline handle it.
     */
    public static boolean tryHandle(
            ServerRuntime runtime,
            ServerPlayer sender,
            UUID owner,
            CompanionId targetId,
            String rawText,
            Audience audience) {
        return tryHandle(runtime, sender, owner, targetId, rawText, audience, 0);
    }

    private static boolean tryHandle(
            ServerRuntime runtime,
            ServerPlayer sender,
            UUID owner,
            CompanionId targetId,
            String rawText,
            Audience audience,
            int depth) {
        if (runtime == null
                || sender == null
                || owner == null
                || !sender.getUUID().equals(owner)) {
            return false;
        }
        Optional<CompanionEntity> found = targetId == null
                ? runtime.companions().find(owner)
                : runtime.companions().findById(targetId);
        if (found.isEmpty()) {
            return false;
        }
        CompanionEntity companion = found.get();
        if (!owner.equals(companion.ownerUuid())) {
            return false;
        }
        String text = normalize(rawText);
        if (text.isEmpty()) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        // Never hijack negated or conditional compound sentences except explicit stop.
        if (matchesStop(lower)) {
            runtime.sessions().stopOne(companion, "stopped by owner order");
            reply(runtime, owner, companion, sender, rawText, "Остановился.", "tosha.local.stop", audience);
            return true;
        }
        if (isCompoundOrNegated(lower)) {
            return false;
        }

        // 1. Look at player / crosshair
        if (matchesLookAtMe(lower)) {
            Vec3 eye = sender.getEyePosition();
            companion.body().holdLook(() -> sender.isAlive() ? sender.getEyePosition() : null, 120);
            companion.getLookControl().setLookAt(eye.x, eye.y, eye.z, 60f, 60f);
            reply(runtime, owner, companion, sender, rawText, "Смотрю на тебя.", "tosha.local.look", audience);
            return true;
        }
        if (matchesLookHere(lower)) {
            Optional<BlockHitResult> hit = raycastBlock(sender);
            if (hit.isPresent()) {
                Vec3 pt = Vec3.atCenterOf(hit.get().getBlockPos());
                companion.body().holdLook(() -> pt, 120);
                companion.getLookControl().setLookAt(pt.x, pt.y, pt.z, 60f, 60f);
                reply(runtime, owner, companion, sender, rawText, "Смотрю туда.", "tosha.local.look", audience);
                return true;
            }
        }

        // 2. Quick status / where are you
        if (matchesStatus(lower)) {
            String desc = companion
                    .executionCoordinator()
                    .current()
                    .map(t -> t.describe() == null ? "" : t.describe())
                    .orElse("");
            String msg = desc.isBlank() ? "Я рядом и свободен. Что делаем?" : "Сейчас занимаюсь: " + desc + ".";
            reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.status", audience);
            return true;
        }
        if (matchesWhere(lower)) {
            BlockPos pos = companion.blockPosition();
            String msg = "Я на координатах " + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + ".";
            reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.where", audience);
            return true;
        }

        // 3. Personal bed memory & sleep roleplay
        if (matchesRememberBed(lower)) {
            return handleRememberBed(runtime, owner, companion, sender, rawText, audience);
        }
        if (matchesGoToBedOrSleep(lower)) {
            return handleSleepOrGoToBed(runtime, owner, companion, sender, rawText, audience);
        }

        // 4. Instant movement commands
        if (matchesCome(lower)) {
            JsonObject args = new JsonObject();
            args.addProperty("target", "owner");
            ToolResult r = runTool(runtime, companion, sender, "go_to", args);
            String msg = r.error() ? "Не могу сейчас подойти: " + r.content() : "Уже иду к тебе!";
            reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.come", audience);
            return true;
        }
        if (matchesFollow(lower)) {
            ToolResult r = runTool(runtime, companion, sender, "follow_player", new JsonObject());
            String msg = r.error() ? "Не получилось пойти за тобой." : "Иду за тобой!";
            reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.follow", audience);
            return true;
        }
        if (matchesStay(lower)) {
            ToolResult r = runTool(runtime, companion, sender, "stay", new JsonObject());
            String msg = r.error() ? "Не получилось остаться здесь." : "Жду здесь.";
            reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.stay", audience);
            return true;
        }

        // 5. Order-independent Russian give / throw ("а ты можешь мне кирку дать алмазную?", "дай поесть")
        if (matchesGive(lower)) {
            return handleGive(runtime, owner, companion, sender, rawText, lower, audience);
        }

        // 6. Instant eat (including cake blocks nearby!) without asking "how many"
        if (matchesEat(lower)) {
            return handleEat(runtime, owner, companion, sender, rawText, lower, audience);
        }

        // 7. Smart pickup with automatic low-value filler cleanup if inventory is full
        if (matchesPickup(lower)) {
            return handlePickup(runtime, owner, companion, sender, rawText, lower, audience);
        }

        // 8. Place torch (crosshair raycast first, else beside player/companion)
        if (matchesPlaceTorch(lower)) {
            return handlePlaceTorch(runtime, owner, companion, sender, rawText, audience);
        }

        // 9. Fell tree (crosshair raycast first, else wood type via 0.506.0 whole-tree felling)
        if (matchesFellTree(lower)) {
            return handleFellTree(runtime, owner, companion, sender, rawText, lower, audience);
        }

        // 10. Attack mobs (crosshair entity first, else Russian mob name)
        if (matchesAttack(lower)) {
            return handleAttack(runtime, owner, companion, sender, rawText, lower, audience);
        }

        // 11. Quick excavation with explicit coords
        Matcher excMatch = EXCAVATE_COORDS.matcher(lower);
        if (excMatch.find()) {
            return handleExcavateBox(runtime, owner, companion, sender, rawText, excMatch, audience);
        }

        // 12. Quick house / tower / bridge
        if (matchesQuickBuild(lower)) {
            return handleQuickBuild(runtime, owner, companion, sender, rawText, lower, audience);
        }

        // 13. Quick mine dirt/sand/cobble/stone/wood near player
        if (matchesQuickMine(lower)) {
            return handleQuickMine(runtime, owner, companion, sender, rawText, lower, audience);
        }

        // 14. Owner-taught voice macros (replay, never recurse macro->macro)
        if (depth == 0 && sender.level() instanceof ServerLevel srvLevel) {
            Optional<String> macroBody = ToshaMacroStore.match(srvLevel.getServer(), owner, text);
            if (macroBody.isPresent()) {
                return handleMacroReplay(
                        runtime, owner, companion, targetId, sender, rawText, macroBody.get(), audience);
            }
        }

        // 15. Tosha v2 extended intents (Phases C & E)
        Optional<dev.friendai.features.conversation.ToshaIntents.Match> ext =
                dev.friendai.features.conversation.ToshaIntents.match(lower);
        if (ext.isPresent()) {
            return handleExtendedIntent(runtime, owner, companion, sender, rawText, ext.get(), audience);
        }

        return false;
    }

    private static boolean handleMacroReplay(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            CompanionId targetId,
            ServerPlayer sender,
            String rawText,
            String body,
            Audience audience) {
        List<String> steps = dev.friendai.features.conversation.ToshaIntents.splitMacroBody(body);
        if (steps.isEmpty()) {
            return false;
        }
        int handledLocally = 0;
        int delegated = 0;
        for (String sub : steps) {
            if (tryHandle(runtime, sender, owner, targetId, sub, audience, 1)) {
                handledLocally++;
            } else {
                delegated++;
                dev.friendai.server.agent.chat.CompanionRouting.deliver(
                        runtime,
                        sender,
                        owner,
                        targetId,
                        sub,
                        dev.friendai.agent.turn.BrainEvent.Source.CHAT,
                        audience);
            }
        }
        String msg = delegated > 0
                ? "Выполняю правило (" + handledLocally + " сразу, " + delegated + " через план)."
                : "Выполнил правило: " + rawText + "!";
        reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.macro_run", audience);
        return true;
    }

    private static boolean handleExtendedIntent(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            dev.friendai.features.conversation.ToshaIntents.Match m,
            Audience audience) {
        if (!(sender.level() instanceof ServerLevel level)) {
            return false;
        }
        var modes = ToshaCompanionService.modes(companion.getUUID());
        return switch (m.kind()) {
            case VISION, PREVIEW_CONFIRM, PREVIEW_NEXT, PREVIEW_CANCEL -> false;
            case ESCORT_ON -> {
                modes.escort = true;
                ToolResult r = runTool(runtime, companion, sender, "follow_player", new JsonObject());
                String msg = r.error()
                        ? "Режим шахтёра включён, но не смог пойти: " + r.content()
                        : "Режим шахтёра включён! Ставлю факелы, слежу за криперами и лавой.";
                reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.escort_on", audience);
                yield true;
            }
            case ESCORT_OFF -> {
                modes.escort = false;
                reply(
                        runtime,
                        owner,
                        companion,
                        sender,
                        rawText,
                        "Выключил режим шахтёра.",
                        "tosha.v2.escort_off",
                        audience);
                yield true;
            }
            case MEDIC_OFF -> {
                modes.medic = false;
                reply(
                        runtime,
                        owner,
                        companion,
                        sender,
                        rawText,
                        "Хорошо, не буду сам лечить.",
                        "tosha.v2.medic_off",
                        audience);
                yield true;
            }
            case MEDIC_ON -> {
                modes.medic = true;
                reply(
                        runtime,
                        owner,
                        companion,
                        sender,
                        rawText,
                        "Режим медика включён, прикрою!",
                        "tosha.v2.medic_on",
                        audience);
                yield true;
            }
            case RESERVE_DURABILITY -> {
                modes.reserveDurability = true;
                reply(
                        runtime,
                        owner,
                        companion,
                        sender,
                        rawText,
                        "Договорились, уберу инструмент в рюкзак при пяти процентах прочности.",
                        "tosha.v2.reserve_durability",
                        audience);
                yield true;
            }
            case MINE_VEIN -> handleMineVein(runtime, owner, companion, sender, rawText, m, audience);
            case COURIER_HOME -> handleCourierHome(runtime, owner, companion, sender, rawText, audience);
            case REMEMBER_HOME ->
                handleRememberPlace(runtime, owner, companion, sender, rawText, "home", "home", audience);
            case REMEMBER_PLACE ->
                handleRememberPlace(runtime, owner, companion, sender, rawText, m.target(), "landmark", audience);
            case GUIDE_TO_PLACE -> {
                JsonObject args = new JsonObject();
                args.addProperty("name", m.target());
                ToolResult r = runTool(runtime, companion, sender, "go_to_place", args);
                if (r.error()) {
                    reply(
                            runtime,
                            owner,
                            companion,
                            sender,
                            rawText,
                            "Не получилось найти место «" + m.target() + "»: " + r.content(),
                            "tosha.v2.guide_err",
                            audience);
                } else {
                    modes.guidePlace = m.target();
                    reply(
                            runtime,
                            owner,
                            companion,
                            sender,
                            rawText,
                            "Веду к «" + m.target() + "»!",
                            "tosha.v2.guide",
                            audience);
                }
                yield true;
            }
            case EQUIP_COMBAT -> handleEquipCombat(runtime, owner, companion, sender, rawText, audience);
            case BRING_LOOT -> handleBringLoot(runtime, owner, companion, sender, rawText, modes, audience);
            case MUSIC_PLAY -> {
                var played = runtime.campfireMusic().play(companion, "another");
                String msg = played.isPresent() && played.get().track() != null
                        ? "Включаю «" + played.get().track().title() + "»!"
                        : "Не нашёл подходящий трек.";
                reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.music", audience);
                yield true;
            }
            case MUSIC_DISC -> {
                var played = runtime.campfireMusic().play(companion, m.target());
                if (played.isEmpty()) {
                    played = runtime.campfireMusic().play(companion, "another");
                }
                String msg = played.isPresent() && played.get().track() != null
                        ? "Ставлю «" + played.get().track().title() + "»!"
                        : "Не нашёл пластинку " + m.target() + ".";
                reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.music_disc", audience);
                yield true;
            }
            case MUSIC_STOP -> {
                runtime.campfireMusic().stop(companion);
                reply(runtime, owner, companion, sender, rawText, "Выключил музыку.", "tosha.v2.music_stop", audience);
                yield true;
            }
            case JOKE -> {
                var jokes = runtime.jokes().entries();
                if (jokes.isEmpty()) {
                    reply(
                            runtime,
                            owner,
                            companion,
                            sender,
                            rawText,
                            "У меня пока закончились байки!",
                            "tosha.v2.joke_empty",
                            audience);
                } else {
                    var pick = jokes.get(level.getRandom().nextInt(jokes.size()));
                    reply(runtime, owner, companion, sender, rawText, pick.text(), "tosha.v2.joke", audience);
                }
                yield true;
            }
            case QUIET_ON -> {
                JsonObject args = new JsonObject();
                args.addProperty("enabled", false);
                ToolResult r = runTool(runtime, companion, sender, "set_companion_chatter", args);
                String msg = r.error() ? "Не получилось: " + r.content() : "Включил режим тишины.";
                reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.quiet_on", audience);
                yield true;
            }
            case QUIET_OFF -> {
                JsonObject args = new JsonObject();
                args.addProperty("enabled", true);
                ToolResult r = runTool(runtime, companion, sender, "set_companion_chatter", args);
                String msg = r.error() ? "Не получилось: " + r.content() : "Снова можно болтать!";
                reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.quiet_off", audience);
                yield true;
            }
            case BOAT_GO -> {
                ToolResult r;
                String msg;
                if ("home".equals(m.target())) {
                    JsonObject args = new JsonObject();
                    args.addProperty("name", "home");
                    r = runTool(runtime, companion, sender, "go_to_place", args);
                    msg = r.error() ? "Не получилось доплыть домой: " + r.content() : "Курс домой!";
                } else {
                    r = runTool(runtime, companion, sender, "cruise_boat", new JsonObject());
                    msg = r.error() ? "Не получилось с лодкой: " + r.content() : "Беру вёсла, поплыли!";
                }
                reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.boat", audience);
                yield true;
            }
            case FARM_WATCH -> {
                JsonObject args = new JsonObject();
                args.addProperty("radius", 8);
                ToolResult r = runTool(runtime, companion, sender, "tend_farm", args);
                String msg =
                        r.error() ? "Не получилось заняться огородом: " + r.content() : "Присматриваю за огородом!";
                reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.farm", audience);
                yield true;
            }
            case BREED_ANIMALS -> {
                JsonObject args = new JsonObject();
                args.addProperty("target", m.target().isEmpty() ? "minecraft:cow" : m.target());
                args.addProperty("pairs", Math.max(1, Math.min(8, m.count())));
                ToolResult r = runTool(runtime, companion, sender, "breed_animals", args);
                String msg =
                        r.error() ? "Не получилось разводить животных: " + r.content() : "Иду кормить и разводить!";
                reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.breed", audience);
                yield true;
            }
            case MACRO_ADD -> {
                ToshaMacroStore.put(level.getServer(), owner, m.target(), m.body());
                reply(
                        runtime,
                        owner,
                        companion,
                        sender,
                        rawText,
                        "Запомнил правило «" + m.target() + "»!",
                        "tosha.v2.macro_add",
                        audience);
                yield true;
            }
            case MACRO_DELETE -> {
                boolean removed = ToshaMacroStore.remove(level.getServer(), owner, m.target());
                String msg = removed ? "Забыл правило «" + m.target() + "»." : "Такого правила не помню.";
                reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.macro_del", audience);
                yield true;
            }
            case MACRO_LIST -> {
                var all = ToshaMacroStore.list(level.getServer(), owner);
                String msg = all.isEmpty()
                        ? "Пока правил нет. Скажи: «запомни: когда я говорю ... — ...»."
                        : "Мои правила: " + String.join(", ", all.keySet()) + ".";
                reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.macro_list", audience);
                yield true;
            }
            case TRUST_PLAYER -> handleTrust(runtime, owner, companion, sender, rawText, m.target(), true, audience);
            case UNTRUST_PLAYER -> handleTrust(runtime, owner, companion, sender, rawText, m.target(), false, audience);
        };
    }

    private static boolean handleMineVein(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            dev.friendai.features.conversation.ToshaIntents.Match m,
            Audience audience) {
        int limit = Math.max(1, Math.min(64, m.count() <= 0 ? 16 : m.count()));
        Optional<BlockHitResult> hit = raycastBlock(sender);
        if (hit.isPresent() && sender.level() instanceof ServerLevel level) {
            BlockPos pos = hit.get().getBlockPos();
            BlockState state = level.getBlockState(pos);
            Identifier id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
            String blockId = id.toString();
            if (blockId.contains("_ore") || state.is(Blocks.ANCIENT_DEBRIS)) {
                JsonObject args = new JsonObject();
                args.addProperty("x", pos.getX());
                args.addProperty("y", pos.getY());
                args.addProperty("z", pos.getZ());
                args.addProperty("vein", true);
                args.addProperty("vein_limit", limit);
                args.addProperty("collect", true);
                args.addProperty("expect", blockId);
                ToolResult r = runTool(runtime, companion, sender, "mine_block_at", args);
                String msg =
                        r.error() ? "Не получилось выкопать жилу: " + r.content() : "Вижу жилу, выкапываю целиком!";
                reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.mine_vein", audience);
                return true;
            }
        }
        if (!m.target().isEmpty()) {
            JsonObject args = new JsonObject();
            args.addProperty("block", m.target());
            args.addProperty("count", limit);
            args.addProperty("near", "me");
            args.addProperty("collect", true);
            ToolResult r = runTool(runtime, companion, sender, "mine_blocks", args);
            String msg =
                    r.error() ? "Не получилось добыть руду: " + r.content() : "Ищу и добываю руду (" + limit + " шт.)!";
            reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.mine_ore", audience);
            return true;
        }
        reply(
                runtime,
                owner,
                companion,
                sender,
                rawText,
                "Наведи прицел на руду или назови её (например, железо).",
                "tosha.v2.mine_vein_miss",
                audience);
        return true;
    }

    private static boolean handleCourierHome(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            Audience audience) {
        BlockPos back = sender.blockPosition();
        JsonObject depositArgs = new JsonObject();
        depositArgs.addProperty("place", "home");
        JsonObject goArgs = new JsonObject();
        goArgs.addProperty("x", back.getX());
        goArgs.addProperty("y", back.getY());
        goArgs.addProperty("z", back.getZ());

        com.google.gson.JsonArray steps = new com.google.gson.JsonArray();
        JsonObject s1 = new JsonObject();
        s1.addProperty("tool", "deposit_items");
        s1.addProperty("args", depositArgs.toString());
        JsonObject s2 = new JsonObject();
        s2.addProperty("tool", "go_to");
        s2.addProperty("args", goArgs.toString());
        steps.add(s1);
        steps.add(s2);

        JsonObject qArgs = new JsonObject();
        qArgs.addProperty("goal", "Отнести лут домой и вернуться");
        qArgs.add("steps", steps);
        ToolResult r = runTool(runtime, companion, sender, "queue_add", qArgs);
        String msg = r.error()
                ? "Скажи «запомни тут дом», когда будем на базе. (" + r.content() + ")"
                : "Бегу разгрузиться домой и сразу вернусь к тебе!";
        reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.courier", audience);
        return true;
    }

    private static boolean handleRememberPlace(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            String name,
            String kind,
            Audience audience) {
        JsonObject args = new JsonObject();
        args.addProperty("name", name);
        args.addProperty("kind", kind);
        args.addProperty("here", true);
        ToolResult r = runTool(runtime, companion, sender, "remember_place", args);
        String msg = r.error()
                ? "Не получилось запомнить место: " + r.content()
                : ("home".equals(name) ? "Запомнил тут наш дом!" : "Запомнил место «" + name + "»!");
        reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.remember_place", audience);
        return true;
    }

    private static boolean handleEquipCombat(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            Audience audience) {
        SimpleContainer inv = companion.inventory();
        String bestHead = null, bestChest = null, bestLegs = null, bestFeet = null;
        int headScore = 0, chestScore = 0, legsScore = 0, feetScore = 0;
        boolean hasShield = false;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
            int score = armorScore(id);
            if (id.endsWith("_helmet") && score > headScore) {
                headScore = score;
                bestHead = id;
            } else if (id.endsWith("_chestplate") && score > chestScore) {
                chestScore = score;
                bestChest = id;
            } else if (id.endsWith("_leggings") && score > legsScore) {
                legsScore = score;
                bestLegs = id;
            } else if (id.endsWith("_boots") && score > feetScore) {
                feetScore = score;
                bestFeet = id;
            } else if (st.is(Items.SHIELD)) {
                hasShield = true;
            }
        }
        int equipped = 0;
        equipped += equipSlot(runtime, companion, sender, bestHead, "head");
        equipped += equipSlot(runtime, companion, sender, bestChest, "chest");
        equipped += equipSlot(runtime, companion, sender, bestLegs, "legs");
        equipped += equipSlot(runtime, companion, sender, bestFeet, "feet");
        if (hasShield) {
            equipped += equipSlot(runtime, companion, sender, "minecraft:shield", "offhand");
        }
        String msg = equipped > 0 ? "Экипировался к бою (" + equipped + " предм.)!" : "В рюкзаке нет брони или щита.";
        reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.equip", audience);
        return true;
    }

    private static int equipSlot(
            ServerRuntime runtime, CompanionEntity companion, ServerPlayer sender, String itemId, String slot) {
        if (itemId == null) return 0;
        JsonObject args = new JsonObject();
        args.addProperty("item", itemId);
        args.addProperty("slot", slot);
        ToolResult r = runTool(runtime, companion, sender, "equip_item", args);
        return r.error() ? 0 : 1;
    }

    private static int armorScore(String id) {
        if (id.contains("netherite_")) return 6;
        if (id.contains("diamond_")) return 5;
        if (id.contains("iron_")) return 4;
        if (id.contains("chainmail_")) return 3;
        if (id.contains("golden_")) return 2;
        if (id.contains("leather_")) return 1;
        return 0;
    }

    private static boolean handleBringLoot(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            ToshaCompanionService.Modes modes,
            Audience audience) {
        SimpleContainer inv = companion.inventory();
        int sent = 0;
        Map<String, Integer> totals = new LinkedHashMap<>();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
            totals.merge(id, st.getCount(), Integer::sum);
        }
        for (Map.Entry<String, Integer> e : totals.entrySet()) {
            if (sent >= 8) break;
            JsonObject args = new JsonObject();
            args.addProperty("item", e.getKey());
            args.addProperty("count", Math.min(64, e.getValue()));
            ToolResult r = runTool(runtime, companion, sender, "give_items", args);
            if (!r.error()) sent++;
        }
        modes.lootSaved = false;
        String msg = sent > 0 ? "Передаю твои вещи (" + sent + " поз.)!" : "В рюкзаке ничего нет.";
        reply(runtime, owner, companion, sender, rawText, msg, "tosha.v2.bring_loot", audience);
        return true;
    }

    private static boolean handleTrust(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            String nameArg,
            boolean trust,
            Audience audience) {
        String playerName = nameArg == null ? "" : nameArg.strip();
        if (playerName.isEmpty() || playerName.contains("игроку") || playerName.equals("ему")) {
            Optional<Entity> hit = raycastEntity(sender, companion);
            if (hit.isPresent() && hit.get() instanceof ServerPlayer targetPlayer) {
                playerName = targetPlayer.getName().getString();
            }
        }
        if (playerName.isEmpty()) {
            reply(
                    runtime,
                    owner,
                    companion,
                    sender,
                    rawText,
                    "Назови ник игрока или посмотри на него.",
                    "tosha.v2.trust_miss",
                    audience);
            return true;
        }
        JsonObject args = new JsonObject();
        args.addProperty("name", playerName);
        ToolResult r = runTool(runtime, companion, sender, trust ? "trust_player" : "untrust_player", args);
        String msg = r.error()
                ? "Не получилось: " + r.content()
                : (trust
                        ? "Запросил доверие для " + playerName + "."
                        : "Запросил отзыв доверия для " + playerName + ".");
        reply(runtime, owner, companion, sender, rawText, msg, trust ? "tosha.v2.trust" : "tosha.v2.untrust", audience);
        return true;
    }

    private static boolean handleRememberBed(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            Audience audience) {
        if (!(sender.level() instanceof ServerLevel level)) {
            return false;
        }
        BlockPos foundBed = null;
        Optional<BlockHitResult> hit = raycastBlock(sender);
        if (hit.isPresent() && level.getBlockState(hit.get().getBlockPos()).getBlock() instanceof BedBlock) {
            foundBed = hit.get().getBlockPos();
        }
        if (foundBed == null) {
            foundBed = findNearestBed(level, sender.blockPosition(), 6, false);
        }
        if (foundBed == null) {
            reply(
                    runtime,
                    owner,
                    companion,
                    sender,
                    rawText,
                    "Посмотри на кровать, которую мне запомнить, или подойди к ней ближе.",
                    "tosha.local.bed_missing",
                    audience);
            return true;
        }
        String dim = level.dimension().identifier().toString();
        ToshaBedStore.save(
                level.getServer(),
                companion.getUUID(),
                new SavedBed(dim, foundBed.getX(), foundBed.getY(), foundBed.getZ()));
        reply(
                runtime,
                owner,
                companion,
                sender,
                rawText,
                "Запомнил! Теперь это моя кровать.",
                "tosha.local.bed_saved",
                audience);
        return true;
    }

    private static boolean handleSleepOrGoToBed(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            Audience audience) {
        if (!(companion.level() instanceof ServerLevel level)) {
            return false;
        }
        String currentDim = level.dimension().identifier().toString();
        BlockPos targetBed = ToshaBedStore.get(level.getServer(), companion.getUUID())
                .filter(b -> b.dimension().equals(currentDim))
                .map(SavedBed::pos)
                .filter(p -> level.hasChunkAt(p) && level.getBlockState(p).getBlock() instanceof BedBlock)
                .orElse(null);
        if (targetBed == null) {
            targetBed = findNearestBed(level, companion.blockPosition(), 16, true);
        }
        if (targetBed == null) {
            targetBed = findNearestBed(level, sender.blockPosition(), 16, true);
        }
        if (targetBed == null) {
            reply(
                    runtime,
                    owner,
                    companion,
                    sender,
                    rawText,
                    "Пока не вижу кровати рядом. Покажи мне кровать и скажи «это твоя кровать».",
                    "tosha.local.bed_not_found",
                    audience);
            return true;
        }
        boolean isNightOrStorm = level.isThundering() || level.isDarkOutside();
        if (isNightOrStorm) {
            JsonObject args = new JsonObject();
            args.addProperty("x", targetBed.getX());
            args.addProperty("y", targetBed.getY());
            args.addProperty("z", targetBed.getZ());
            args.addProperty("until_morning", true);
            ToolResult r = runTool(runtime, companion, sender, "sleep", args);
            String msg = r.error() ? "Не получилось лечь спать: " + r.content() : "Иду спать в свою кровать!";
            reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.sleep", audience);
        } else {
            JsonObject args = new JsonObject();
            args.addProperty("x", targetBed.getX());
            args.addProperty("y", targetBed.getY());
            args.addProperty("z", targetBed.getZ());
            runTool(runtime, companion, sender, "go_to", args);
            reply(
                    runtime,
                    owner,
                    companion,
                    sender,
                    rawText,
                    "Сейчас ещё день, но я пойду к своей кровати и подожду там.",
                    "tosha.local.bed_go",
                    audience);
        }
        return true;
    }

    private static boolean handleEat(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            String lower,
            Audience audience) {
        if (!(companion.level() instanceof ServerLevel level)) {
            return false;
        }
        boolean mentionsCake = lower.contains("торт");
        if (mentionsCake) {
            BlockPos cakePos = findNearestCake(level, companion.blockPosition(), 8);
            if (cakePos == null) {
                cakePos = findNearestCake(level, sender.blockPosition(), 8);
            }
            if (cakePos != null && level.getBlockState(cakePos).getBlock() instanceof CakeBlock) {
                BlockState state = level.getBlockState(cakePos);
                int bites = state.getValue(CakeBlock.BITES);
                if (bites < 6) {
                    level.setBlock(cakePos, state.setValue(CakeBlock.BITES, bites + 1), 3);
                } else {
                    level.removeBlock(cakePos, false);
                }
                companion.hunger().eat(2, 0.1f);
                companion.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT);
                reply(
                        runtime,
                        owner,
                        companion,
                        sender,
                        rawText,
                        "Ммм, вкусный тортик! Откусил кусочек.",
                        "tosha.local.eat_cake",
                        audience);
                return true;
            }
        }
        Optional<ItemAlias> matched = matchItem(lower);
        String foodId = null;
        if (matched.isPresent()) {
            Item candidate = BuiltInRegistries.ITEM.getValue(
                    Identifier.tryParse(matched.get().itemId()));
            if (candidate.getDefaultInstance().get(DataComponents.FOOD) != null) {
                foodId = matched.get().itemId();
            }
        }
        if (foodId == null && !hasAnyCarriedFood(companion.inventory())) {
            reply(
                    runtime,
                    owner,
                    companion,
                    sender,
                    rawText,
                    "У меня с собой нет еды. Брось что-нибудь рядом — я подберу и поем!",
                    "tosha.local.eat_none",
                    audience);
            return true;
        }
        JsonObject args = new JsonObject();
        if (foodId != null) {
            args.addProperty("item", foodId);
        }
        ToolResult r = runTool(runtime, companion, sender, "eat", args);
        String msg = r.error() ? "Не смог поесть: " + r.content() : "Хорошо, сейчас съем одну штучку!";
        reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.eat", audience);
        return true;
    }

    private static boolean handlePickup(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            String lower,
            Audience audience) {
        boolean freedSpace = false;
        if (isInventoryFull(companion.inventory())) {
            freedSpace = freeOneSlot(companion);
        }
        JsonObject args = new JsonObject();
        args.addProperty("radius", 12);
        Optional<ItemAlias> specific = matchItem(lower);
        if (specific.isPresent() && !lower.contains("вещи") && !lower.contains("всё") && !lower.contains("все")) {
            args.addProperty("item", specific.get().itemId());
        }
        ToolResult r = runTool(runtime, companion, sender, "pickup_items", args);
        String msg;
        if (r.error()) {
            msg = "Не получилось подобрать: " + r.content();
        } else if (freedSpace) {
            msg = "Освободил место в инвентаре и иду подбирать!";
        } else {
            msg = "Сейчас подберу рядом!";
        }
        reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.pickup", audience);
        return true;
    }

    private static boolean handlePlaceTorch(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            Audience audience) {
        if (companion.inventory().countItem(Items.TORCH) <= 0) {
            if (companion.creativeMode()) {
                companion.inventory().addItem(new ItemStack(Items.TORCH, 16));
            } else {
                reply(
                        runtime,
                        owner,
                        companion,
                        sender,
                        rawText,
                        "У меня нет факелов. Дай мне факел, и я сразу поставлю!",
                        "tosha.local.torch_none",
                        audience);
                return true;
            }
        }
        JsonObject args = new JsonObject();
        args.addProperty("block", "minecraft:torch");
        Optional<BlockHitResult> hit = raycastBlock(sender);
        if (hit.isPresent()) {
            BlockPos placeAt = hit.get().getBlockPos().relative(hit.get().getDirection());
            if (placeAt.distSqr(companion.blockPosition()) <= 24 * 24) {
                args.addProperty("x", placeAt.getX());
                args.addProperty("y", placeAt.getY());
                args.addProperty("z", placeAt.getZ());
            }
        }
        ToolResult r = runTool(runtime, companion, sender, "place_block", args);
        String msg = r.error() ? "Не получилось поставить факел: " + r.content() : "Ставлю факел!";
        reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.torch", audience);
        return true;
    }

    private static boolean handleFellTree(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            String lower,
            Audience audience) {
        JsonObject args = new JsonObject();
        String woodType = matchWood(lower);
        Optional<BlockHitResult> hit = raycastBlock(sender);
        if (hit.isPresent() && sender.level() instanceof ServerLevel level) {
            BlockPos hp = hit.get().getBlockPos();
            BlockState st = level.getBlockState(hp);
            if (st.is(BlockTags.LOGS) || st.is(BlockTags.LEAVES)) {
                args.addProperty("x", hp.getX());
                args.addProperty("y", hp.getY());
                args.addProperty("z", hp.getZ());
                args.addProperty("radius", 8);
                if (woodType == null && st.is(BlockTags.LOGS)) {
                    woodType = BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
                }
            }
        }
        if (woodType != null) {
            args.addProperty("type", woodType);
        }
        ToolResult r = runTool(runtime, companion, sender, "fell_tree", args);
        String msg =
                r.error() ? "Не вижу подходящего дерева рядом: " + r.content() : "Понял, иду рубить дерево целиком!";
        reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.fell", audience);
        return true;
    }

    private static boolean handleAttack(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            String lower,
            Audience audience) {
        String mobId = matchMob(lower);
        if (mobId == null) {
            Optional<Entity> aimed = raycastEntity(sender, companion);
            if (aimed.isPresent()) {
                mobId = BuiltInRegistries.ENTITY_TYPE
                        .getKey(aimed.get().getType())
                        .toString();
            }
        }
        if (mobId == null) {
            return false;
        }
        JsonObject args = new JsonObject();
        args.addProperty("target", mobId);
        args.addProperty("count", extractCount(lower, 4, 16));
        args.addProperty("radius", 24);
        ToolResult r = runTool(runtime, companion, sender, "attack", args);
        String msg = r.error() ? "Не могу атаковать: " + r.content() : "Вижу цель, иду разбираться!";
        reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.attack", audience);
        return true;
    }

    private static boolean handleExcavateBox(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            Matcher m,
            Audience audience) {
        int x1 = Integer.parseInt(m.group(1));
        int y1 = Integer.parseInt(m.group(2));
        int z1 = Integer.parseInt(m.group(3));
        int x2 = Integer.parseInt(m.group(4));
        int y2 = Integer.parseInt(m.group(5));
        int z2 = Integer.parseInt(m.group(6));
        long vol = (Math.abs((long) x2 - x1) + 1) * (Math.abs((long) y2 - y1) + 1) * (Math.abs((long) z2 - z1) + 1);
        if (vol > 4096) {
            reply(
                    runtime,
                    owner,
                    companion,
                    sender,
                    rawText,
                    "Слишком большая область — максимум 4096 блоков за раз.",
                    "tosha.local.excavate_limit",
                    audience);
            return true;
        }
        JsonObject box = new JsonObject();
        box.addProperty("x1", x1);
        box.addProperty("y1", y1);
        box.addProperty("z1", z1);
        box.addProperty("x2", x2);
        box.addProperty("y2", y2);
        box.addProperty("z2", z2);
        JsonObject args = new JsonObject();
        args.addProperty("shape", "box");
        args.add("box", box);
        ToolResult r = runTool(runtime, companion, sender, "excavate", args);
        String msg = r.error() ? "Не получилось выкопать: " + r.content() : "Начинаю копать указанную область!";
        reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.excavate", audience);
        return true;
    }

    private static boolean handleQuickBuild(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            String lower,
            Audience audience) {
        JsonObject gen = new JsonObject();
        if (lower.contains("башн")) {
            int height = Math.max(4, Math.min(24, extractCount(lower, 8, 24)));
            gen.addProperty("type", "tower");
            gen.addProperty("size", 5);
            gen.addProperty("height", height);
            gen.addProperty("walls", "minecraft:cobblestone");
        } else if (lower.contains("мост")) {
            int length = Math.max(3, Math.min(32, extractCount(lower, 8, 32)));
            gen.addProperty("type", "bridge");
            gen.addProperty("length", length);
            gen.addProperty("width", 3);
            gen.addProperty("block", "minecraft:oak_planks");
        } else if (lower.contains("дом") || lower.contains("домик")) {
            int w = lower.contains("больш") ? 7 : 5;
            int d = lower.contains("больш") ? 7 : 5;
            Matcher size = SIZE_2D.matcher(lower);
            if (size.find()) {
                w = Math.max(5, Math.min(15, Integer.parseInt(size.group(1))));
                d = Math.max(5, Math.min(15, Integer.parseInt(size.group(2))));
            }
            gen.addProperty("type", "house");
            gen.addProperty("width", w);
            gen.addProperty("depth", d);
            gen.addProperty("walls", "minecraft:oak_planks");
            gen.addProperty("floor", "minecraft:cobblestone");
            gen.addProperty("roof", "minecraft:oak_planks");
            gen.addProperty("roof_style", "flat");
            gen.addProperty("door", "none");
            gen.addProperty("windows", "none");
            gen.addProperty("torches", false);
        } else {
            return false;
        }
        JsonObject args = new JsonObject();
        args.addProperty("generator", gen.toString());
        args.addProperty("clear_site", true);
        args.addProperty("gather", true);
        ToolResult r = runTool(runtime, companion, sender, "build_structure", args);
        String msg = r.error()
                ? "Не получилось начать стройку: " + r.content()
                : "Отлично, начинаю строить! (Нажми R в меню если нужно выбрать место)";
        reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.build", audience);
        return true;
    }

    private static boolean handleGive(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            String lower,
            Audience audience) {
        Optional<ItemAlias> itemOpt = matchItem(lower);
        if (itemOpt.isEmpty()) {
            return false;
        }
        ItemAlias alias = itemOpt.get();
        int count = extractCount(lower, 1, 64);
        Identifier id = Identifier.tryParse(alias.itemId());
        if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) {
            return false;
        }
        Item item = BuiltInRegistries.ITEM.getValue(id);
        int carried = companion.inventory().countItem(item);
        if (carried >= count) {
            JsonObject args = new JsonObject();
            args.addProperty("item", alias.itemId());
            args.addProperty("count", count);
            ToolResult r = runTool(runtime, companion, sender, "give_items", args);
            String msg = r.error() ? "Не смог передать: " + r.content() : "Уже несу тебе " + alias.displayRu() + "!";
            reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.give", audience);
            return true;
        }
        if (companion.creativeMode()) {
            JsonObject args = new JsonObject();
            args.addProperty("item", alias.itemId());
            args.addProperty("count", count);
            args.addProperty("destination", "owner");
            ToolResult r = runTool(runtime, companion, sender, "create_item", args);
            String msg = r.error()
                    ? "Не получилось создать предмет: " + r.content()
                    : "Держи, уже передаю " + alias.displayRu() + (count > 1 ? " (" + count + " шт.)" : "") + "!";
            reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.give_creative", audience);
            return true;
        }
        // Survival honesty: never hallucinate giving an item the companion does not carry!
        String msg = carried > 0
                ? "У меня сейчас есть только " + carried + " шт. — сейчас передам."
                : "У меня сейчас нет " + alias.displayRu() + " с собой.";
        if (carried > 0) {
            JsonObject args = new JsonObject();
            args.addProperty("item", alias.itemId());
            args.addProperty("count", carried);
            runTool(runtime, companion, sender, "give_items", args);
        }
        reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.give_missing", audience);
        return true;
    }

    private static boolean handleQuickMine(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String rawText,
            String lower,
            Audience audience) {
        String blockId = null;
        if (lower.contains("песок") || lower.contains("песка") || lower.contains("песку")) {
            blockId = "minecraft:sand";
        } else if (lower.contains("земл")) {
            blockId = "minecraft:dirt";
        } else if (lower.contains("булыжн")) {
            blockId = "minecraft:cobblestone";
        } else if (lower.contains("камн") || lower.contains("камень")) {
            blockId = "minecraft:stone";
        } else if (lower.contains("угол") || lower.contains("угля")) {
            blockId = "minecraft:coal_ore";
        } else if (lower.contains("грави")) {
            blockId = "minecraft:gravel";
        }
        if (blockId == null) {
            return false;
        }
        int count = extractCount(lower, 8, 64);
        JsonObject args = new JsonObject();
        args.addProperty("block", blockId);
        args.addProperty("count", count);
        args.addProperty("near", "me");
        args.addProperty("collect", true);
        ToolResult r = runTool(runtime, companion, sender, "mine_blocks", args);
        String msg =
                r.error() ? "Не получилось начать добычу: " + r.content() : "Понял, иду добывать (" + count + " шт.)!";
        reply(runtime, owner, companion, sender, rawText, msg, "tosha.local.mine", audience);
        return true;
    }

    private static ToolResult runTool(
            ServerRuntime runtime, CompanionEntity companion, ServerPlayer sender, String name, JsonObject args) {
        ToolCall call = new ToolCall("tosha-" + System.nanoTime(), name, args, args.toString(), null);
        return runtime.sessions()
                .runOwnerOrder(companion, call, sender.getName().getString());
    }

    private static void reply(
            ServerRuntime runtime,
            UUID owner,
            CompanionEntity companion,
            ServerPlayer sender,
            String ownerText,
            String replyText,
            String key,
            Audience audience) {
        runtime.sessions()
                .debug()
                .logOf(owner)
                .add(
                        LogKind.MANUAL,
                        "tosha local: " + key + " -> " + companion.getName().getString());
        runtime.sessions().speakDirect(companion, replyText, audience, sender.getUUID());
        Caller caller = new Caller(sender.getUUID(), sender.getName().getString(), AccessLevel.OWNER);
        runtime.sessions().recordLocalExchange(owner, companion, caller, ownerText, replyText, key, audience);
    }

    private static boolean freeOneSlot(CompanionEntity companion) {
        SimpleContainer inv = companion.inventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && LOW_VALUE_FILLERS.contains(stack.getItem())) {
                companion.spawnAtLocation((ServerLevel) companion.level(), stack.copy());
                inv.setItem(i, ItemStack.EMPTY);
                return true;
            }
        }
        return false;
    }

    private static boolean isInventoryFull(SimpleContainer inv) {
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasAnyCarriedFood(SimpleContainer inv) {
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.get(DataComponents.FOOD) != null) {
                return true;
            }
        }
        return false;
    }

    private static BlockPos findNearestBed(ServerLevel level, BlockPos center, int radius, boolean unoccupiedOnly) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dy = -3; dy <= 3; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos pos = center.offset(dx, dy, dz);
                    if (!level.hasChunkAt(pos)) continue;
                    BlockState st = level.getBlockState(pos);
                    if (st.getBlock() instanceof BedBlock) {
                        if (unoccupiedOnly && st.hasProperty(BedBlock.OCCUPIED) && st.getValue(BedBlock.OCCUPIED)) {
                            continue;
                        }
                        double d = pos.distSqr(center);
                        if (d < bestDist) {
                            bestDist = d;
                            best = pos;
                        }
                    }
                }
            }
        }
        return best;
    }

    private static BlockPos findNearestCake(ServerLevel level, BlockPos center, int radius) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos pos = center.offset(dx, dy, dz);
                    if (!level.hasChunkAt(pos)) continue;
                    if (level.getBlockState(pos).is(Blocks.CAKE)) {
                        double d = pos.distSqr(center);
                        if (d < bestDist) {
                            bestDist = d;
                            best = pos;
                        }
                    }
                }
            }
        }
        return best;
    }

    private static Optional<BlockHitResult> raycastBlock(ServerPlayer player) {
        HitResult hit = player.pick(RAYCAST_RANGE, 1.0F, false);
        if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
            return Optional.of(bhr);
        }
        return Optional.empty();
    }

    private static Optional<Entity> raycastEntity(ServerPlayer player, CompanionEntity self) {
        Vec3 eye = player.getEyePosition();
        Vec3 look = player.getViewVector(1.0F);
        Vec3 end = eye.add(look.scale(RAYCAST_RANGE));
        AABB box =
                player.getBoundingBox().expandTowards(look.scale(RAYCAST_RANGE)).inflate(1.5);
        EntityHitResult hit = ProjectileUtil.getEntityHitResult(
                player,
                eye,
                end,
                box,
                e -> e != self && e != player && !(e instanceof ItemEntity) && e.isAlive() && e.isPickable(),
                RAYCAST_RANGE * RAYCAST_RANGE);
        return hit == null ? Optional.empty() : Optional.of(hit.getEntity());
    }

    private static String normalize(String raw) {
        if (raw == null) return "";
        String t = raw.strip().replaceAll("^[\\s,!?.]+|[\\s!?.]+$", "");
        t = MULTI_SPACE.matcher(t).replaceAll(" ");
        t = t.replaceFirst(
                "(?iuU)^(?:пожалуйста[,\\s]+|ну[,\\s]+|а\\s+ты\\s+можешь[,\\s]+|ты\\s+можешь[,\\s]+|можешь[,\\s]+|давай[,\\s]+|эй[,\\s]+|друг[,\\s]+)+",
                "");
        t = t.replaceFirst("(?iuU)[,\\s]+пожалуйста$", "");
        return t.strip();
    }

    private static boolean isCompoundOrNegated(String lower) {
        return Pattern.compile(
                        "(?iuU)(?:^|\\s)(?:если|потому\\s+что|а\\s+потом|сначала|потом|не\\s+(?:строй|копай|руби|давай|бей|убивай|трогай|иди|ставь))(?:\\s|$)")
                .matcher(lower)
                .find();
    }

    private static boolean matchesStop(String l) {
        return l.matches("(?iuU)(?:стоп|отмена|отмени|хватит|прекрати|остановись|замри|stop|cancel)");
    }

    private static boolean matchesLookAtMe(String l) {
        return l.matches(
                "(?iuU)(?:(?:по)?смотри\\s+на\\s+меня|на\\s+меня\\s+(?:по)?смотри|глянь\\s+на\\s+меня|повернись\\s+ко\\s+мне)");
    }

    private static boolean matchesLookHere(String l) {
        return l.matches("(?iuU)(?:(?:по)?смотри\\s+(?:сюда|туда|вот\\s+сюда|вот\\s+туда)|глянь\\s+(?:сюда|туда))");
    }

    private static boolean matchesStatus(String l) {
        return l.matches("(?iuU)(?:статус|чем\\s+(?:ты\\s+)?занят|что\\s+(?:ты\\s+)?делаешь|какая\\s+задача|status)");
    }

    private static boolean matchesWhere(String l) {
        return l.matches("(?iuU)(?:ты\\s+где|где\\s+ты|координаты|where)");
    }

    private static boolean matchesRememberBed(String l) {
        return l.contains("твоя кровать")
                || l.contains("запомни кровать")
                || l.contains("твоё место")
                || l.contains("твое место");
    }

    private static boolean matchesGoToBedOrSleep(String l) {
        return l.contains("на свою кровать")
                || l.contains("к своей кровати")
                || l.contains("своя кровать")
                || l.matches("(?iuU).*(?:пошли|идём|идем|иди|ложись|пора)\\s+спать.*")
                || l.equals("спи")
                || l.equals("поспи");
    }

    private static boolean matchesCome(String l) {
        return l.matches(
                "(?iuU)(?:ко\\s+мне|(?:иди|подойди|поднимись|спустись|беги|прыгни|приди)(?:\\s+(?:вверх|вниз|быстро|сюда))?\\s+ко\\s+мне|подойди\\s+сюда|иди\\s+сюда|сюда)");
    }

    private static boolean matchesFollow(String l) {
        return l.matches(
                "(?iuU)(?:за\\s+мной|следуй(?:\\s+за\\s+мной)?|пойдём(?:\\s+со\\s+мной)?|пойдем(?:\\s+со\\s+мной)?|идём\\s+со\\s+мной|идем\\s+со\\s+мной|follow)");
    }

    private static boolean matchesStay(String l) {
        return l.matches(
                "(?iuU)(?:стой(?:\\s+здесь|\\s+тут)?|жди(?:\\s+здесь|\\s+тут|\\s+меня)?|оставайся\\s+(?:здесь|тут)|stay)");
    }

    private static boolean matchesGive(String l) {
        return l.matches("(?iuU).*(?<![\\p{L}])(?:дай|дать|дашь|скинь|брось|кинь|передай|отдай|подари)(?![\\p{L}]).*");
    }

    private static boolean matchesEat(String l) {
        return l.matches(
                "(?iuU).*(?<![\\p{L}])(?:поешь|съешь|скушай|покушай|покушайте|скушаешь|поешька)(?![\\p{L}]).*");
    }

    private static boolean matchesPickup(String l) {
        return l.matches("(?iuU).*(?:подбер|забер|подбир|собери\\s+(?:еду|вещи|предметы|дроп|всё|все)).*");
    }

    private static boolean matchesPlaceTorch(String l) {
        return l.matches("(?iuU).*(?:поставь|воткни|зажги).*факел.*");
    }

    private static boolean matchesFellTree(String l) {
        return l.matches(
                "(?iuU).*(?:сруби|руби).*(?:дерев|ёлочк|елочк|ёлку|елку|ель|дуб|берёз|берез|сосн|акаци|джунг|вишн).*");
    }

    private static boolean matchesAttack(String l) {
        return l.matches("(?iuU).*(?:убей|атакуй|прикончи|ударь|разберись\\s+с).*");
    }

    private static boolean matchesQuickBuild(String l) {
        if (l.contains("?") || l.matches("(?iuU).*(?:как|зачем|почему|стоит\\s+ли)\\s+.*(?:постро|сдела).*")) {
            return false;
        }
        return l.matches(
                "(?iuU).*(?:постро(?:й|ить|йте)?|сдела(?:й|ть)\\s+постройку|сооруд(?:и|ить)).*(?:дом(?:ик)?|башн|мост).*");
    }

    private static boolean matchesQuickMine(String l) {
        return l.matches(
                "(?iuU).*(?:добуд|накопа|копай|выкопай).*(?:песк|песок|земл|булыжн|камн|камень|угол|угля|грави).*");
    }

    private static int extractCount(String lower, int fallback, int max) {
        Matcher m = NUMBER_PATTERN.matcher(lower);
        if (m.find()) {
            int val = Integer.parseInt(m.group(1));
            if (val > 0) {
                return Math.min(max, val);
            }
        }
        return fallback;
    }

    private static Optional<ItemAlias> matchItem(String lower) {
        for (ItemAlias alias : ITEM_ALIASES) {
            if (alias.stem.matcher(lower).find()) {
                return Optional.of(alias);
            }
        }
        // Fallback: explicit english item id like "minecraft:bread" or "diamond_pickaxe".
        Matcher idMatcher =
                Pattern.compile("(?:minecraft:)?([a-z][a-z0-9_]{2,40})").matcher(lower);
        while (idMatcher.find()) {
            String candidate = idMatcher.group(1);
            Identifier id = Identifier.tryParse("minecraft:" + candidate);
            if (id != null
                    && BuiltInRegistries.ITEM.containsKey(id)
                    && !id.getPath().equals("air")) {
                return Optional.of(new ItemAlias(null, id.toString(), candidate));
            }
        }
        return Optional.empty();
    }

    private static String matchMob(String lower) {
        for (var e : MOB_ALIASES.entrySet()) {
            if (lower.contains(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    private static String matchWood(String lower) {
        for (var e : WOOD_ALIASES.entrySet()) {
            if (lower.contains(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    private static List<ItemAlias> buildItemAliases() {
        // Ordered from specific (diamond pickaxe) to general (diamond / pickaxe).
        return List.of(
                item("алмазн\\w*.*кирк|кирк\\w*.*алмазн", "minecraft:diamond_pickaxe", "алмазную кирку"),
                item("незерит\\w*.*кирк|кирк\\w*.*незерит", "minecraft:netherite_pickaxe", "незеритовую кирку"),
                item("железн\\w*.*кирк|кирк\\w*.*железн", "minecraft:iron_pickaxe", "железную кирку"),
                item("каменн\\w*.*кирк|кирк\\w*.*каменн", "minecraft:stone_pickaxe", "каменную кирку"),
                item("деревян\\w*.*кирк|кирк\\w*.*деревян", "minecraft:wooden_pickaxe", "деревянную кирку"),
                item("алмазн\\w*.*меч|меч\\w*.*алмазн", "minecraft:diamond_sword", "алмазный меч"),
                item("незерит\\w*.*меч|меч\\w*.*незерит", "minecraft:netherite_sword", "незеритовый меч"),
                item("железн\\w*.*меч|меч\\w*.*железн", "minecraft:iron_sword", "железный меч"),
                item("алмазн\\w*.*топор|топор\\w*.*алмазн", "minecraft:diamond_axe", "алмазный топор"),
                item("железн\\w*.*топор|топор\\w*.*железн", "minecraft:iron_axe", "железный топор"),
                item("алмазн\\w*.*лопат|лопат\\w*.*алмазн", "minecraft:diamond_shovel", "алмазную лопату"),
                item("железн\\w*.*лопат|лопат\\w*.*железн", "minecraft:iron_shovel", "железную лопату"),
                item("золот\\w*\\s+яблок", "minecraft:golden_apple", "золотое яблоко"),
                item("кирк", "minecraft:iron_pickaxe", "железную кирку"),
                item("(?<![\\p{L}])меч", "minecraft:iron_sword", "железный меч"),
                item("топор", "minecraft:iron_axe", "железный топор"),
                item("лопат", "minecraft:iron_shovel", "железную лопату"),
                item("(?<![\\p{L}])щит", "minecraft:shield", "щит"),
                item("(?<![\\p{L}])лук(?![\\p{L}])", "minecraft:bow", "лук"),
                item("стрел", "minecraft:arrow", "стрелы"),
                item("факел", "minecraft:torch", "факел"),
                item("хлеб", "minecraft:bread", "хлеб"),
                item("яблок", "minecraft:apple", "яблоко"),
                item("торт", "minecraft:cake", "торт"),
                item("печень", "minecraft:cookie", "печенье"),
                item("морков", "minecraft:carrot", "морковь"),
                item("стейк|жарен\\w*\\s+говяд", "minecraft:cooked_beef", "стейк"),
                item("алмаз", "minecraft:diamond", "алмаз"),
                item("изумруд", "minecraft:emerald", "изумруд"),
                item("желез\\w*\\s+слит|желез", "minecraft:iron_ingot", "железо"),
                item("золот\\w*\\s+слит|золот", "minecraft:gold_ingot", "золото"),
                item("булыжн", "minecraft:cobblestone", "булыжник"),
                item("земл", "minecraft:dirt", "землю"),
                item("песок|песк", "minecraft:sand", "песок"),
                item("угол|угл", "minecraft:coal", "уголь"),
                item("нитк|нить|нити", "minecraft:string", "нить"),
                item("доск", "minecraft:oak_planks", "доски"),
                item("брёвн|бревн|дров", "minecraft:oak_log", "брёвна"),
                item("верстак", "minecraft:crafting_table", "верстак"),
                item("печк|печь", "minecraft:furnace", "печь"),
                item("сундук", "minecraft:chest", "сундук"),
                item("кроват", "minecraft:red_bed", "кровать"),
                item("лодк", "minecraft:oak_boat", "лодку"),
                item("ведр", "minecraft:water_bucket", "ведро воды"),
                item("элитр", "minecraft:elytra", "элитры"),
                item("ед[ыуа]|поесть", "minecraft:bread", "хлеб"));
    }

    private static ItemAlias item(String regex, String id, String displayRu) {
        return new ItemAlias(Pattern.compile("(?iuU)" + regex), id, displayRu);
    }

    private static Map<String, String> buildMobAliases() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("паук", "minecraft:spider");
        map.put("зомби", "minecraft:zombie");
        map.put("скелет", "minecraft:skeleton");
        map.put("крипер", "minecraft:creeper");
        map.put("эндермен", "minecraft:enderman");
        map.put("ведьм", "minecraft:witch");
        map.put("слиз", "minecraft:slime");
        map.put("фантом", "minecraft:phantom");
        map.put("утоплен", "minecraft:drowned");
        map.put("кадастр", "minecraft:husk");
        map.put("разбойник", "minecraft:pillager");
        map.put("моб", "minecraft:zombie");
        map.put("коров", "minecraft:cow");
        map.put("свин", "minecraft:pig");
        map.put("овц", "minecraft:sheep");
        map.put("куриц", "minecraft:chicken");
        return map;
    }

    private static Map<String, String> buildWoodAliases() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("ёлочк", "minecraft:spruce_log");
        map.put("елочк", "minecraft:spruce_log");
        map.put("ёлк", "minecraft:spruce_log");
        map.put("елк", "minecraft:spruce_log");
        map.put("ель", "minecraft:spruce_log");
        map.put("сосн", "minecraft:spruce_log");
        map.put("берёз", "minecraft:birch_log");
        map.put("берез", "minecraft:birch_log");
        map.put("дуб", "minecraft:oak_log");
        map.put("акаци", "minecraft:acacia_log");
        map.put("вишн", "minecraft:cherry_log");
        map.put("джунг", "minecraft:jungle_log");
        map.put("мангр", "minecraft:mangrove_log");
        return map;
    }
}
