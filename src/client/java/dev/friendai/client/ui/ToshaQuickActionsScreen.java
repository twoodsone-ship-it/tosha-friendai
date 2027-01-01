package dev.friendai.client.ui;

import dev.friendai.client.FriendaiClient;
import dev.friendai.presentation.companion.CompanionSnapshot;
import dev.friendai.protocol.control.ControlRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * Fast one-click actions menu for Tosha: movement, torch, tree felling, pickup, quick house, sleep,
 * singleplayer creative supply toggle, and searchable item delivery (1 / 16 / 64).
 */
public final class ToshaQuickActionsScreen extends Screen {
    private record ItemChoice(String id, String name, String searchName) {}

    private static final int[] AMOUNTS = {1, 16, 64};
    private static final int ROW_H = 20;
    private static final int GAP = 4;
    private static final int RESULT_COUNT = 5;

    private final Screen parent;
    private final Button[] results = new Button[RESULT_COUNT];
    private final ItemChoice[] choices = new ItemChoice[RESULT_COUNT];
    private final Button[] countButtons = new Button[AMOUNTS.length];
    private Button creativeButton;
    private List<ItemChoice> allItems = List.of();
    private String query = "";
    private int count = 16;

    public ToshaQuickActionsScreen(Screen parent) {
        super(Component.literal("Быстрые действия — Тоша"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int panelW = Math.min(340, width - 20);
        int left = (width - panelW) / 2;
        int y = Math.max(16, (height - 230) / 2);

        int col3 = (panelW - GAP * 2) / 3;
        addAction(left, y, col3, "Ко мне", () -> sendOrder("ко мне"));
        addAction(left + col3 + GAP, y, col3, "За мной", () -> sendOrder("за мной"));
        addAction(left + (col3 + GAP) * 2, y, col3, "Жди здесь", () -> sendOrder("стой"));
        y += ROW_H + GAP;

        addAction(left, y, col3, "Поставь факел", () -> sendOrder("поставь факел"));
        addAction(left + col3 + GAP, y, col3, "Сруби дерево", () -> sendOrder("сруби дерево"));
        addAction(left + (col3 + GAP) * 2, y, col3, "Подбери вещи", () -> sendOrder("подбери вещи"));
        y += ROW_H + GAP;

        addAction(left, y, col3, "Домик 5×5", () -> sendOrder("построй маленький домик"));
        addAction(left + col3 + GAP, y, col3, "Иди спать", () -> sendOrder("иди на свою кровать"));
        addAction(left + (col3 + GAP) * 2, y, col3, "Стоп!", () -> {
            CompanionRequests.send(new ControlRequest.Stop());
            onClose();
        });
        y += ROW_H + GAP + 2;

        creativeButton = addRenderableWidget(Button.builder(creativeLabel(), b -> toggleCreative())
                .bounds(left, y, panelW, ROW_H)
                .build());
        y += ROW_H + GAP + 6;

        // Search box + stack count selector
        int searchW = panelW - 3 * 30 - GAP * 3;
        EditBox search = new EditBox(font, left, y, searchW, ROW_H, Component.literal("Поиск предмета"));
        search.setMaxLength(48);
        search.setHint(Component.literal("Предмет (напр. кирка, bread, torch)..."));
        search.setValue(query);
        search.setResponder(text -> {
            query = text;
            refreshResults();
        });
        addRenderableWidget(search);

        int bx = left + searchW + GAP;
        for (int i = 0; i < AMOUNTS.length; i++) {
            int amount = AMOUNTS[i];
            countButtons[i] = addRenderableWidget(Button.builder(
                            Component.literal((amount == count ? "[" + amount + "]" : String.valueOf(amount))), b -> {
                                count = amount;
                                refreshCounts();
                            })
                    .bounds(bx + i * 34, y, 30, ROW_H)
                    .build());
        }
        y += ROW_H + GAP;

        for (int i = 0; i < RESULT_COUNT; i++) {
            int idx = i;
            results[i] = addRenderableWidget(Button.builder(Component.empty(), b -> {
                        ItemChoice choice = choices[idx];
                        if (choice != null) {
                            sendOrder("дай " + count + " " + choice.id());
                        }
                    })
                    .bounds(left, y + i * (ROW_H + 2), panelW, ROW_H)
                    .build());
        }

        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> onClose())
                .bounds((width - 110) / 2, Math.min(height - 26, y + RESULT_COUNT * (ROW_H + 2) + 8), 110, 20)
                .build());

        loadItems();
        refreshCounts();
        refreshResults();
    }

    private void addAction(int x, int y, int w, String label, Runnable action) {
        addRenderableWidget(Button.builder(Component.literal(label), b -> action.run())
                .bounds(x, y, w, ROW_H)
                .build());
    }

    private void sendOrder(String text) {
        CompanionRequests.send(new ControlRequest.SendChat(text));
        onClose();
    }

    private boolean creativeEnabled() {
        return FriendaiClient.companionSession()
                .viewState()
                .snapshot()
                .map(CompanionSnapshot::creativeMode)
                .orElse(false);
    }

    private Component creativeLabel() {
        return Component.literal("Творческий режим Тоши (бесконечная выдача): " + (creativeEnabled() ? "ВКЛ" : "ВЫКЛ"));
    }

    private void toggleCreative() {
        boolean next = !creativeEnabled();
        CompanionRequests.send(new ControlRequest.SetCreativeMode(next));
        if (creativeButton != null) {
            creativeButton.setMessage(
                    Component.literal("Творческий режим Тоши (бесконечная выдача): " + (next ? "ВКЛ" : "ВЫКЛ")));
        }
    }

    private void refreshCounts() {
        for (int i = 0; i < AMOUNTS.length; i++) {
            int amt = AMOUNTS[i];
            if (countButtons[i] != null) {
                countButtons[i].setMessage(Component.literal(amt == count ? "[" + amt + "]" : String.valueOf(amt)));
            }
        }
    }

    private void loadItems() {
        if (!allItems.isEmpty()) {
            return;
        }
        List<ItemChoice> list = new ArrayList<>();
        for (Item item : BuiltInRegistries.ITEM) {
            if (item == Items.AIR) continue;
            String id = BuiltInRegistries.ITEM.getKey(item).toString();
            String name = new ItemStack(item).getHoverName().getString();
            String search = (name + " " + id).toLowerCase(Locale.ROOT);
            list.add(new ItemChoice(id, name, search));
        }
        allItems = list;
    }

    private void refreshResults() {
        String q = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        List<ItemChoice> matches = new ArrayList<>(RESULT_COUNT);
        if (q.isEmpty()) {
            for (String preferred : List.of(
                    "minecraft:diamond_pickaxe",
                    "minecraft:torch",
                    "minecraft:bread",
                    "minecraft:cooked_beef",
                    "minecraft:oak_planks")) {
                allItems.stream()
                        .filter(c -> c.id().equals(preferred))
                        .findFirst()
                        .ifPresent(matches::add);
            }
        } else {
            for (ItemChoice item : allItems) {
                if (item.searchName().contains(q)) {
                    matches.add(item);
                    if (matches.size() >= RESULT_COUNT) break;
                }
            }
        }
        for (int i = 0; i < RESULT_COUNT; i++) {
            if (i < matches.size()) {
                choices[i] = matches.get(i);
                results[i].setMessage(Component.literal("Выдать " + choices[i].name() + " × " + count));
                results[i].visible = true;
                results[i].active = true;
            } else {
                choices[i] = null;
                results[i].visible = false;
                results[i].active = false;
            }
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(g, mouseX, mouseY, partialTick);
        int titleY = Math.max(4, (height - 230) / 2 - 14);
        g.text(font, title, (width - font.width(title)) / 2, titleY, 0xFFFFFFFF, true);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().setScreenAndShow(parent);
    }
}
