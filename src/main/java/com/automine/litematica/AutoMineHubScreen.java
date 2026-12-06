package com.automine.litematica;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.util.function.Supplier;

/**
 * Unified clickable control Hub for Litematica AutoMiner.
 * Lets the user toggle every feature on/off and adjust 3x3 settings in one screen.
 */
public class AutoMineHubScreen extends Screen {

    private static final int PANEL_WIDTH = 320;
    private static final int PANEL_HEIGHT = 206;

    private final AutoMineConfig config;
    private final Supplier<String> statusSupplier;
    private final Runnable onConfigChanged;
    private final Runnable onRescan;

    private int panelX;
    private int panelY;

    public AutoMineHubScreen(
            AutoMineConfig config,
            Supplier<String> statusSupplier,
            Runnable onConfigChanged,
            Runnable onRescan
    ) {
        super(Text.literal("Litematica AutoMiner Hub"));
        this.config = config;
        this.statusSupplier = statusSupplier;
        this.onConfigChanged = onConfigChanged;
        this.onRescan = onRescan;
    }

    @Override
    protected void init() {
        super.init();
        panelX = (this.width - PANEL_WIDTH) / 2;
        panelY = (this.height - PANEL_HEIGHT) / 2;

        int leftX = panelX + 14;
        int rightX = panelX + 164;
        int btnW = 142;
        int btnH = 20;

        // Row 1: Main AutoMine toggle & Mining Mode
        int row1Y = panelY + 46;
        this.addDrawableChild(ButtonWidget.builder(toggleText("AutoMine", config.enabled), btn -> {
            config.enabled = !config.enabled;
            btn.setMessage(toggleText("AutoMine", config.enabled));
            onConfigChanged.run();
        }).dimensions(leftX, row1Y, btnW, btnH).build());

        this.addDrawableChild(ButtonWidget.builder(modeText(), btn -> {
            cycleMode();
            btn.setMessage(modeText());
            onConfigChanged.run();
        }).dimensions(rightX, row1Y, btnW, btnH).build());

        // Row 2: Layer-by-layer & Auto Walk
        int row2Y = panelY + 72;
        this.addDrawableChild(ButtonWidget.builder(toggleText("Tung Layer", config.layerByLayer), btn -> {
            config.layerByLayer = !config.layerByLayer;
            btn.setMessage(toggleText("Tung Layer", config.layerByLayer));
            onConfigChanged.run();
        }).dimensions(leftX, row2Y, btnW, btnH).build());

        this.addDrawableChild(ButtonWidget.builder(toggleText("Tu Di Chuyen", config.autoWalk), btn -> {
            config.autoWalk = !config.autoWalk;
            btn.setMessage(toggleText("Tu Di Chuyen", config.autoWalk));
            onConfigChanged.run();
        }).dimensions(rightX, row2Y, btnW, btnH).build());

        // Row 3: Orange Layer Outline & Strict Bounds
        int row3Y = panelY + 98;
        this.addDrawableChild(ButtonWidget.builder(toggleText("Khung Cam", config.renderLayers), btn -> {
            config.renderLayers = !config.renderLayers;
            btn.setMessage(toggleText("Khung Cam", config.renderLayers));
            onConfigChanged.run();
        }).dimensions(leftX, row3Y, btnW, btnH).build());

        this.addDrawableChild(ButtonWidget.builder(toggleText("Khoa Khung", config.strictBounds), btn -> {
            config.strictBounds = !config.strictBounds;
            btn.setMessage(toggleText("Khoa Khung", config.strictBounds));
            onConfigChanged.run();
        }).dimensions(rightX, row3Y, btnW, btnH).build());

        // Row 4: 3x3 Pickaxe Slot & Minimum 3x3 Score
        int row4Y = panelY + 124;
        this.addDrawableChild(ButtonWidget.builder(slotText(), btn -> {
            cycle3x3Slot();
            btn.setMessage(slotText());
            onConfigChanged.run();
        }).dimensions(leftX, row4Y, btnW, btnH).build());

        this.addDrawableChild(ButtonWidget.builder(minScoreText(), btn -> {
            cycleMinScore();
            btn.setMessage(minScoreText());
            onConfigChanged.run();
        }).dimensions(rightX, row4Y, btnW, btnH).build());

        // Row 5: Rescan Schematic & Close Hub
        int row5Y = panelY + 154;
        this.addDrawableChild(ButtonWidget.builder(
                Text.literal("Quet Lai Layer").formatted(Formatting.GOLD),
                btn -> onRescan.run()
        ).dimensions(leftX, row5Y, btnW, btnH).build());

        this.addDrawableChild(ButtonWidget.builder(
                Text.literal("Dong Hub (ESC)"),
                btn -> this.close()
        ).dimensions(rightX, row5Y, btnW, btnH).build());
    }

    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        super.renderBackground(context, mouseX, mouseY, delta);

        // Dark translucent hub body & header
        context.fill(panelX, panelY, panelX + PANEL_WIDTH, panelY + PANEL_HEIGHT, 0xD814161D);
        context.fill(panelX, panelY, panelX + PANEL_WIDTH, panelY + 38, 0xE61E212B);

        // Orange 1px outline around hub
        int border = 0xFFFF8C00;
        context.fill(panelX, panelY, panelX + PANEL_WIDTH, panelY + 1, border);
        context.fill(panelX, panelY + PANEL_HEIGHT - 1, panelX + PANEL_WIDTH, panelY + PANEL_HEIGHT, border);
        context.fill(panelX, panelY, panelX + 1, panelY + PANEL_HEIGHT, border);
        context.fill(panelX + PANEL_WIDTH - 1, panelY, panelX + PANEL_WIDTH, panelY + PANEL_HEIGHT, border);
        context.fill(panelX + 1, panelY + 38, panelX + PANEL_WIDTH - 1, panelY + 39, 0xAAFF8C00);
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);

        int centerX = panelX + PANEL_WIDTH / 2;
        context.drawCenteredTextWithShadow(
                this.textRenderer,
                Text.literal("LITEMATICA AUTOMINER HUB").formatted(Formatting.BOLD),
                centerX,
                panelY + 9,
                0xFFFF9900
        );
        context.drawCenteredTextWithShadow(
                this.textRenderer,
                Text.literal(statusSupplier.get()),
                centerX,
                panelY + 23,
                0xFFCCCCCC
        );
        context.drawCenteredTextWithShadow(
                this.textRenderer,
                Text.literal("Right Shift: Mo/Dong Hub  |  K: Bat/Tat nhanh"),
                centerX,
                panelY + 185,
                0xFF999999
        );
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    private Text toggleText(String label, boolean enabled) {
        return Text.literal(label + ": ")
                .append(Text.literal(enabled ? "ON" : "OFF")
                        .formatted(enabled ? Formatting.GREEN : Formatting.RED));
    }

    private Text modeText() {
        String name = switch (config.mode) {
            case AUTO -> "AUTO";
            case FORCE_3X3 -> "3x3";
            case FORCE_1X1 -> "1x1";
        };
        return Text.literal("Che do: ")
                .append(Text.literal(name).formatted(Formatting.AQUA));
    }

    private Text slotText() {
        String slot = (config.pickaxe3x3Slot < 0)
                ? "AUTO"
                : ("O #" + (config.pickaxe3x3Slot + 1));
        return Text.literal("Cup 3x3: ")
                .append(Text.literal(slot).formatted(Formatting.YELLOW));
    }

    private Text minScoreText() {
        return Text.literal("Min 3x3: ")
                .append(Text.literal(config.min3x3Score + "/9").formatted(Formatting.YELLOW));
    }

    private void cycleMode() {
        config.mode = switch (config.mode) {
            case AUTO -> AutoMineConfig.MineMode.FORCE_3X3;
            case FORCE_3X3 -> AutoMineConfig.MineMode.FORCE_1X1;
            case FORCE_1X1 -> AutoMineConfig.MineMode.AUTO;
        };
    }

    private void cycle3x3Slot() {
        if (config.pickaxe3x3Slot >= 8) {
            config.pickaxe3x3Slot = -1;
        } else {
            config.pickaxe3x3Slot++;
        }
    }

    private void cycleMinScore() {
        config.min3x3Score = (config.min3x3Score >= 9) ? 1 : (config.min3x3Score + 1);
    }
}
