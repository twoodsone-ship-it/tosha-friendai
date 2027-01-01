package dev.friendai.client.ui;

import com.mojang.blaze3d.platform.InputConstants;
import dev.friendai.protocol.control.ControlRequest;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * 6-sector hold-to-open radial quick-order wheel bound to {@code G}:
 * move mouse toward a sector and release {@code G} (or click) to dispatch the order.
 */
public final class ToshaRadialScreen extends Screen {
    private record Sector(String label, String chatOrder, boolean isStop) {}

    private static final Sector[] SECTORS = {
        new Sector("Сюда", "ко мне", false),
        new Sector("Факел", "поставь факел сюда", false),
        new Sector("Добыть", "выкопай вот эту руду", false),
        new Sector("Атакуй", "убей вон того", false),
        new Sector("Разгрузи", "отнеси вещи домой и вернись", false),
        new Sector("Стоп", "", true),
    };

    private static KeyMapping openKey;
    private int selected = -1;

    public ToshaRadialScreen() {
        super(Component.literal("Тоша — быстрое колесо"));
    }

    public static void register() {
        openKey = KeyMappingHelper.registerKeyMapping(
                new KeyMapping("key.friendai.tosha_radial", InputConstants.KEY_G, ClientKeys.category()));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (openKey == null || mc.player == null) return;
            if (openKey.isDown() && mc.gui.screen() == null) {
                mc.gui.setScreen(new ToshaRadialScreen());
            } else if (!openKey.isDown() && mc.gui.screen() instanceof ToshaRadialScreen radial) {
                radial.triggerAndClose();
            }
        });
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        int cx = width / 2;
        int cy = height / 2;
        int radius = 78;
        double dx = mouseX - cx;
        double dy = mouseY - cy;
        if (Math.hypot(dx, dy) >= 18) {
            double angle = Math.atan2(dy, dx) + Math.PI / 2.0;
            if (angle < 0) angle += Math.PI * 2.0;
            selected = (int) Math.floor((angle / (Math.PI * 2.0)) * SECTORS.length) % SECTORS.length;
        } else {
            selected = -1;
        }

        // Center hub
        g.fill(cx - 24, cy - 12, cx + 24, cy + 12, 0xB0000000);
        g.centeredText(font, Component.literal("Тоша"), cx, cy - 4, 0xFFFFFFFF);

        for (int i = 0; i < SECTORS.length; i++) {
            double mid = -Math.PI / 2.0 + (i + 0.5) * (Math.PI * 2.0 / SECTORS.length);
            int sx = cx + (int) Math.round(Math.cos(mid) * radius);
            int sy = cy + (int) Math.round(Math.sin(mid) * radius);
            boolean active = i == selected;
            int w = Math.max(66, font.width(SECTORS[i].label()) + 14);
            int h = 20;
            int bg = active ? (SECTORS[i].isStop() ? 0xDDAA2222 : 0xDD2E7D32) : 0xB0181818;
            int border = active ? 0xFFFFFFFF : 0x88888888;
            g.fill(sx - w / 2 - 1, sy - h / 2 - 1, sx + w / 2 + 1, sy + h / 2 + 1, border);
            g.fill(sx - w / 2, sy - h / 2, sx + w / 2, sy + h / 2, bg);
            g.centeredText(font, Component.literal(SECTORS[i].label()), sx, sy - 4, 0xFFFFFFFF);
        }
    }

    private void triggerAndClose() {
        int pick = selected;
        onClose();
        if (pick >= 0 && pick < SECTORS.length) {
            Sector s = SECTORS[pick];
            if (s.isStop()) {
                CompanionRequests.send(new ControlRequest.Stop());
            } else {
                CompanionRequests.send(new ControlRequest.SendChat(s.chatOrder()));
            }
        }
    }

    @Override
    public boolean keyReleased(net.minecraft.client.input.KeyEvent event) {
        if (openKey != null && openKey.matches(event)) {
            triggerAndClose();
            return true;
        }
        return super.keyReleased(event);
    }

    @Override
    public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent event, boolean doubleClick) {
        if (selected >= 0) {
            triggerAndClose();
            return true;
        }
        onClose();
        return true;
    }
}
