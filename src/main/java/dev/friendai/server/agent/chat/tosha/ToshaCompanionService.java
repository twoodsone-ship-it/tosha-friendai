package dev.friendai.server.agent.chat.tosha;

import com.google.gson.JsonObject;
import dev.friendai.agent.llm.model.ToolCall;
import dev.friendai.entity.CompanionEntity;
import dev.friendai.foundation.conversation.Audience;
import dev.friendai.server.runtime.ServerRuntime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Lightweight server-tick coordinator for Tosha's live companion modes:
 * mining escort (auto-torches, creeper/lava radar, close defense), tool-durability protection (5% warning),
 * combat medic (auto-heal item + extinguish fire + cover), owner death loot rescue, and GPS guide particles.
 */
public final class ToshaCompanionService {
    public static final class Modes {
        public boolean escort;
        public boolean medic = true;
        public boolean reserveDurability = true;
        public String guidePlace = "";
        public long lastTorchTick;
        public long lastCreeperAlertMs;
        public long lastLavaAlertMs;
        public long lastMedicMs;
        public long lastFireMs;
        public long lastAttackMs;
        public boolean durabilityWarned;
        public boolean lootSaved;
        public BlockPos pendingLootPos;
        public String pendingLootDim = "";
        public long pendingLootPickupTick;
    }

    private static final Map<UUID, Modes> MODES = new ConcurrentHashMap<>();
    private static long serverTickCounter;

    private ToshaCompanionService() {}

    public static Modes modes(UUID companionUuid) {
        return MODES.computeIfAbsent(companionUuid, id -> new Modes());
    }

    public static void clearGuide(UUID companionUuid) {
        Modes m = MODES.get(companionUuid);
        if (m != null) {
            m.guidePlace = "";
        }
    }

    public static void onOwnerDied(ServerRuntime runtime, ServerPlayer player) {
        if (runtime == null || player == null || !(player.level() instanceof ServerLevel level)) {
            return;
        }
        Optional<CompanionEntity> found = runtime.companions().find(player.getUUID());
        if (found.isEmpty()) {
            return;
        }
        CompanionEntity companion = found.get();
        if (!companion.isAlive() || companion.level() != level) {
            return;
        }
        if (companion.distanceToSqr(player) > 64.0 * 64.0) {
            return;
        }
        Modes mode = modes(companion.getUUID());
        BlockPos deathPos = player.blockPosition();
        mode.pendingLootPos = deathPos;
        mode.pendingLootDim = level.dimension().identifier().toString();
        mode.pendingLootPickupTick = serverTickCounter + 12;
        mode.lootSaved = false;

        JsonObject goArgs = new JsonObject();
        goArgs.addProperty("x", deathPos.getX());
        goArgs.addProperty("y", deathPos.getY());
        goArgs.addProperty("z", deathPos.getZ());
        runTool(runtime, companion, player, "go_to", goArgs);
        runtime.sessions().speakDirect(companion, "Спасаю твои вещи!", Audience.PUBLIC, player.getUUID());
    }

    public static void onOwnerRespawned(ServerRuntime runtime, ServerPlayer player) {
        if (runtime == null || player == null) {
            return;
        }
        Optional<CompanionEntity> found = runtime.companions().find(player.getUUID());
        if (found.isEmpty()) {
            return;
        }
        CompanionEntity companion = found.get();
        Modes mode = modes(companion.getUUID());
        if (mode.lootSaved) {
            runtime.sessions()
                    .speakDirect(
                            companion,
                            "Я собрал твои вещи! Скажи «принеси вещи» — принесу.",
                            Audience.PUBLIC,
                            player.getUUID());
        }
    }

    /** Called every server tick from {@link ServerRuntime#tick()}. */
    public static void tick(ServerRuntime runtime) {
        serverTickCounter++;
        if (serverTickCounter % 10 != 0 || runtime == null) {
            return;
        }
        MinecraftServer server = runtime.server();
        if (server == null) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!player.isAlive() || !(player.level() instanceof ServerLevel level)) {
                continue;
            }
            Optional<CompanionEntity> found = runtime.companions().find(player.getUUID());
            if (found.isEmpty()) {
                continue;
            }
            CompanionEntity companion = found.get();
            if (!companion.isAlive() || companion.level() != level) {
                continue;
            }
            Modes mode = modes(companion.getUUID());
            tickPendingLootPickup(runtime, companion, player, level, mode);
            tickDurabilityGuard(runtime, companion, player, mode);
            tickGuideParticles(companion, player, level, mode);
            if (mode.escort) {
                tickEscort(runtime, companion, player, level, mode, nowMs);
            }
            if (mode.medic) {
                tickMedic(runtime, companion, player, level, mode, nowMs);
            }
        }
    }

    private static void tickPendingLootPickup(
            ServerRuntime runtime, CompanionEntity companion, ServerPlayer player, ServerLevel level, Modes mode) {
        if (mode.pendingLootPos == null || serverTickCounter < mode.pendingLootPickupTick) {
            return;
        }
        String currentDim = level.dimension().identifier().toString();
        if (!currentDim.equals(mode.pendingLootDim)) {
            return;
        }
        if (companion.blockPosition().distSqr(mode.pendingLootPos) > 10 * 10) {
            if (serverTickCounter - mode.pendingLootPickupTick > 200) {
                mode.pendingLootPos = null;
            }
            return;
        }
        AABB box = new AABB(mode.pendingLootPos).inflate(10.0);
        List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, box);
        int collected = 0;
        for (ItemEntity drop : drops) {
            if (!drop.isAlive() || drop.getItem().isEmpty()) continue;
            ItemStack remainder = companion.inventory().addItem(drop.getItem().copy());
            if (remainder.isEmpty()) {
                drop.discard();
                collected++;
            } else if (remainder.getCount() < drop.getItem().getCount()) {
                drop.setItem(remainder);
                collected++;
            }
        }
        if (collected > 0) {
            mode.lootSaved = true;
            // Also place a visible torch beacon if available
            tryPlaceTorchNear(companion, level, mode.pendingLootPos);
        }
        mode.pendingLootPos = null;
    }

    private static void tickDurabilityGuard(
            ServerRuntime runtime, CompanionEntity companion, ServerPlayer player, Modes mode) {
        ItemStack held = companion.getMainHandItem();
        if (held.isEmpty() || !held.isDamageableItem()) {
            mode.durabilityWarned = false;
            return;
        }
        int max = held.getMaxDamage();
        if (max <= 0) {
            return;
        }
        double leftFraction = (max - held.getDamageValue()) / (double) max;
        if (leftFraction <= 0.05) {
            if (!mode.durabilityWarned) {
                mode.durabilityWarned = true;
                String itemName = held.getHoverName().getString();
                if (mode.reserveDurability) {
                    // Move almost-broken tool into inventory bag so it never shatters completely
                    ItemStack copy = held.copy();
                    if (companion.inventory().canAddItem(copy)) {
                        companion.inventory().addItem(copy);
                        companion.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
                    }
                }
                runtime.sessions()
                        .speakDirect(
                                companion,
                                itemName + " почти сломалась, нужна починка!",
                                Audience.PUBLIC,
                                player.getUUID());
            }
        } else {
            mode.durabilityWarned = false;
        }
    }

    private static void tickGuideParticles(
            CompanionEntity companion, ServerPlayer player, ServerLevel level, Modes mode) {
        if (mode.guidePlace.isEmpty()) {
            return;
        }
        if (companion.executionCoordinator().current().isEmpty()) {
            mode.guidePlace = "";
            return;
        }
        Vec3 from = player.position().add(0, 1.0, 0);
        Vec3 to = companion.position().add(0, 1.2, 0);
        for (int i = 1; i <= 5; i++) {
            double t = i / 6.0;
            double px = from.x + (to.x - from.x) * t;
            double py = from.y + (to.y - from.y) * t;
            double pz = from.z + (to.z - from.z) * t;
            level.sendParticles(ParticleTypes.END_ROD, px, py, pz, 1, 0.03, 0.03, 0.03, 0.0);
        }
    }

    private static void tickEscort(
            ServerRuntime runtime,
            CompanionEntity companion,
            ServerPlayer player,
            ServerLevel level,
            Modes mode,
            long nowMs) {
        BlockPos playerPos = player.blockPosition();
        // 1. Auto-torch when dark and no torch nearby
        if (serverTickCounter - mode.lastTorchTick >= 60
                && level.getBrightness(LightLayer.BLOCK, playerPos) < 8
                && !hasTorchNearby(level, playerPos, 6)) {
            if (tryPlaceTorchNear(companion, level, playerPos)) {
                mode.lastTorchTick = serverTickCounter;
            }
        }

        // 2. Creeper behind player radar (>100 deg from look direction, <=10 blocks)
        Vec3 look = player.getLookAngle();
        double lookLen = Math.hypot(look.x, look.z);
        if (lookLen > 0.01 && nowMs - mode.lastCreeperAlertMs >= 8_000) {
            double lx = look.x / lookLen;
            double lz = look.z / lookLen;
            List<Creeper> creepers = level.getEntitiesOfClass(
                    Creeper.class, player.getBoundingBox().inflate(10.0));
            for (Creeper c : creepers) {
                double dx = c.getX() - player.getX();
                double dz = c.getZ() - player.getZ();
                double dist = Math.hypot(dx, dz);
                if (dist > 0.5 && (lx * (dx / dist) + lz * (dz / dist)) < -0.17) {
                    mode.lastCreeperAlertMs = nowMs;
                    runtime.sessions()
                            .speakDirect(companion, "Осторожно, сзади крипер!", Audience.PUBLIC, player.getUUID());
                    break;
                }
            }
        }

        // 3. Lava ahead radar (2..4 blocks ahead)
        if (lookLen > 0.01 && nowMs - mode.lastLavaAlertMs >= 10_000) {
            double lx = look.x / lookLen;
            double lz = look.z / lookLen;
            for (int d = 2; d <= 4; d++) {
                int bx = (int) Math.floor(player.getX() + lx * d);
                int bz = (int) Math.floor(player.getZ() + lz * d);
                for (int dy = 0; dy >= -2; dy--) {
                    BlockPos check = new BlockPos(bx, player.getBlockY() + dy, bz);
                    if (level.getFluidState(check).is(FluidTags.LAVA)) {
                        mode.lastLavaAlertMs = nowMs;
                        runtime.sessions().speakDirect(companion, "Впереди лава!", Audience.PUBLIC, player.getUUID());
                        return;
                    }
                }
            }
        }

        // 4. Auto-defense against close monsters when idle (3 s cooldown, exact entity-type attack args)
        if (companion.executionCoordinator().current().isEmpty() && nowMs - mode.lastAttackMs >= 3_000) {
            List<Monster> threats = level.getEntitiesOfClass(
                    Monster.class, player.getBoundingBox().inflate(6.0));
            if (!threats.isEmpty()) {
                mode.lastAttackMs = nowMs;
                attackEntityType(runtime, companion, player, threats.get(0));
            }
        }
    }

    private static void attackEntityType(
            ServerRuntime runtime,
            CompanionEntity companion,
            ServerPlayer owner,
            net.minecraft.world.entity.LivingEntity target) {
        String entityType = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE
                .getKey(target.getType())
                .toString();
        JsonObject args = new JsonObject();
        args.addProperty("target", entityType);
        args.addProperty("count", 1);
        args.addProperty("radius", 8);
        runTool(runtime, companion, owner, "attack", args);
    }

    private static void tickMedic(
            ServerRuntime runtime,
            CompanionEntity companion,
            ServerPlayer player,
            ServerLevel level,
            Modes mode,
            long nowMs) {
        if (companion.distanceToSqr(player) > 8.0 * 8.0) {
            return;
        }
        // Extinguish owner on fire
        if (player.isOnFire() && nowMs - mode.lastFireMs >= 10_000) {
            mode.lastFireMs = nowMs;
            int bucketSlot = findItemSlot(companion.inventory(), Items.WATER_BUCKET);
            if (bucketSlot >= 0) {
                player.clearFire();
                level.playSound(
                        null, player.blockPosition(), SoundEvents.BUCKET_EMPTY, SoundSource.PLAYERS, 0.7f, 1.1f);
                level.sendParticles(
                        ParticleTypes.SPLASH,
                        player.getX(),
                        player.getY() + 0.6,
                        player.getZ(),
                        12,
                        0.3,
                        0.4,
                        0.3,
                        0.1);
                runtime.sessions().speakDirect(companion, "Тушу тебя водой!", Audience.PUBLIC, player.getUUID());
            } else {
                JsonObject args = new JsonObject();
                args.addProperty("target", "owner");
                runTool(runtime, companion, player, "extinguish_fire", args);
                runtime.sessions().speakDirect(companion, "Прикрываю, тушу огонь!", Audience.PUBLIC, player.getUUID());
            }
        }

        // Heal low HP (<= 3 hearts = 6.0f)
        if (player.getHealth() <= 6.0f && nowMs - mode.lastMedicMs >= 20_000) {
            String healId = findHealingItemId(companion.inventory());
            if (healId != null) {
                mode.lastMedicMs = nowMs;
                JsonObject args = new JsonObject();
                args.addProperty("item", healId);
                args.addProperty("count", 1);
                runTool(runtime, companion, player, "give_items", args);
                runtime.sessions().speakDirect(companion, "Держи, лечись!", Audience.PUBLIC, player.getUUID());
            }
        }

        // Cover owner by attacking the mob that recently hit them
        var attacker = player.getLastHurtByMob();
        if (attacker instanceof Monster
                && attacker.isAlive()
                && player.tickCount - player.getLastHurtByMobTimestamp() <= 100
                && companion.executionCoordinator().current().isEmpty()
                && nowMs - mode.lastAttackMs >= 3_000) {
            mode.lastAttackMs = nowMs;
            attackEntityType(runtime, companion, player, attacker);
        }
    }

    private static String findHealingItemId(SimpleContainer inv) {
        if (findItemSlot(inv, Items.ENCHANTED_GOLDEN_APPLE) >= 0) return "minecraft:enchanted_golden_apple";
        if (findItemSlot(inv, Items.GOLDEN_APPLE) >= 0) return "minecraft:golden_apple";
        if (findItemSlot(inv, Items.SPLASH_POTION) >= 0) return "minecraft:splash_potion";
        if (findItemSlot(inv, Items.POTION) >= 0) return "minecraft:potion";
        return null;
    }

    private static int findItemSlot(SimpleContainer inv, Item item) {
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.is(item)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean hasTorchNearby(ServerLevel level, BlockPos center, int radius) {
        for (int dx = -radius; dx <= radius; dx += 2) {
            for (int dz = -radius; dz <= radius; dz += 2) {
                for (int dy = -2; dy <= 2; dy++) {
                    BlockState state = level.getBlockState(center.offset(dx, dy, dz));
                    if (state.is(Blocks.TORCH) || state.is(Blocks.WALL_TORCH) || state.is(Blocks.SOUL_TORCH)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean tryPlaceTorchNear(CompanionEntity companion, ServerLevel level, BlockPos around) {
        int slot = findItemSlot(companion.inventory(), Items.TORCH);
        if (slot < 0) {
            return false;
        }
        for (BlockPos candidate : List.of(around, around.north(), around.south(), around.east(), around.west())) {
            BlockPos below = candidate.below();
            if (level.getBlockState(candidate).isAir()
                    && level.getBlockState(below).isFaceSturdy(level, below, Direction.UP)) {
                level.setBlock(candidate, Blocks.TORCH.defaultBlockState(), 3);
                companion.inventory().getItem(slot).shrink(1);
                return true;
            }
        }
        return false;
    }

    private static void runTool(
            ServerRuntime runtime, CompanionEntity companion, ServerPlayer owner, String name, JsonObject args) {
        ToolCall call = new ToolCall("tosha-svc-" + System.nanoTime(), name, args, args.toString(), null);
        runtime.sessions().runOwnerOrder(companion, call, owner.getName().getString());
    }
}
