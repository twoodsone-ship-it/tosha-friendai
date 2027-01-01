package dev.friendai.client.ui;

import com.mojang.blaze3d.platform.InputConstants;
import dev.friendai.FriendaiMod;
import dev.friendai.client.FriendaiClient;
import dev.friendai.presentation.companion.CompanionSnapshot;
import dev.friendai.presentation.companion.CompanionVitals;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/** Compact top-right companion status HUD (name, HP, food, current task). Toggle with {@code H}. */
public final class ToshaStatusHud {
    private static boolean visible = true;
    private static KeyMapping toggleKey;

    private ToshaStatusHud() {}

    public static void register() {
        toggleKey = KeyMappingHelper.registerKeyMapping(
                new KeyMapping("key.friendai.tosha_hud", InputConstants.KEY_H, ClientKeys.category()));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (toggleKey != null && toggleKey.consumeClick()) {
                visible = !visible;
            }
        });
        HudElementRegistry.addLast(FriendaiMod.id("tosha_status"), ToshaStatusHud::render);
    }

    private static void render(GuiGraphicsExtractor g, DeltaTracker delta) {
        if (!visible) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || mc.gui.screen() != null) {
            return;
        }
        CompanionSnapshot snap =
                FriendaiClient.companionSession().viewState().snapshot().orElse(null);
        if (snap == null || !snap.present()) {
            return;
        }
        Font font = mc.font;
        String name = snap.companionName() == null || snap.companionName().isBlank() ? "Тоша" : snap.companionName();
        CompanionVitals v = snap.vitals() == null ? CompanionVitals.NONE : snap.vitals();
        int hp = Math.round(v.health());
        int maxHp = Math.max(1, Math.round(v.maxHealth()));
        String line1 = name + "  §c❤ " + hp + "/" + maxHp + "  §6🍗 " + v.food();
        String task = snap.currentTask() == null ? "" : snap.currentTask().strip();
        if (task.length() > 28) task = task.substring(0, 25) + "...";
        String line2 = snap.thinking() ? "§eДумает…" : (task.isEmpty() ? "§7Свободен" : "§a" + task);

        int w = Math.max(font.width(Component.literal(line1)), font.width(Component.literal(line2))) + 12;
        int h = 26;
        int x = g.guiWidth() - w - 8;
        int y = 8;
        g.fill(x, y, x + w, y + h, 0x90000000);
        g.fill(x, y, x + w, y + 1, 0xAAFFFFFF);
        g.fill(x, y + h - 1, x + w, y + h, 0xAA333333);
        g.text(font, Component.literal(line1).getVisualOrderText(), x + 6, y + 4, 0xFFFFFFFF, true);
        g.text(font, Component.literal(line2).getVisualOrderText(), x + 6, y + 14, 0xFFE0E0E0, true);
    }
}
