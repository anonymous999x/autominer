package com.automine.litematica;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Fabric Client Mod for Minecraft 1.21.11
 * Auto-mines blocks conflicting with Litematica schematics strictly layer-by-layer (top-down)
 * with horizontal 3x3 center-targeting and vanilla attackKey holding.
 */
public class LitematicaAutoMiner implements ClientModInitializer {

    private static final KeyBinding.Category MOD_CATEGORY =
            KeyBinding.Category.create(Identifier.of("litematica_automine", "main"));

    private final AutoMineConfig config = new AutoMineConfig();
    private final SchematicBounds schematicBounds = new SchematicBounds();

    private KeyBinding toggleKey;
    private SchematicScanner.MiningTarget currentTarget = null;
    private boolean holdingAttack = false;
    private int activeLayerY = Integer.MIN_VALUE;
    private int layerRefreshTicks = 0;
    private int cooldownTicks = 0;
    private int statusTickCounter = 0;
    private float lastHealth = -1.0f;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.litematica_automine.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_K,
                MOD_CATEGORY
        ));

        registerCommands();
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommandManager.literal("automine")
                        .then(ClientCommandManager.literal("start").executes(ctx -> {
                            config.enabled = true;
                            currentTarget = null;
                            layerRefreshTicks = 0;
                            ctx.getSource().sendFeedback(Text.literal("[AutoMine 3x3] Started."));
                            return 1;
                        }))
                        .then(ClientCommandManager.literal("stop").executes(ctx -> {
                            config.enabled = false;
                            currentTarget = null;
                            releaseAttack(MinecraftClient.getInstance());
                            ctx.getSource().sendFeedback(Text.literal("[AutoMine 3x3] Stopped."));
                            return 1;
                        }))
                        .then(ClientCommandManager.literal("mode")
                                .then(ClientCommandManager.argument("mode", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String raw = StringArgumentType.getString(ctx, "mode").toLowerCase(Locale.ROOT);
                                            switch (raw) {
                                                case "auto" -> config.mode = AutoMineConfig.MineMode.AUTO;
                                                case "3x3" -> config.mode = AutoMineConfig.MineMode.FORCE_3X3;
                                                case "1x1" -> config.mode = AutoMineConfig.MineMode.FORCE_1X1;
                                                default -> {
                                                    ctx.getSource().sendFeedback(Text.literal(
                                                            "[AutoMine 3x3] Invalid mode. Use: auto | 3x3 | 1x1"));
                                                    return 0;
                                                }
                                            }
                                            currentTarget = null;
                                            releaseAttack(MinecraftClient.getInstance());
                                            ctx.getSource().sendFeedback(Text.literal(
                                                    "[AutoMine 3x3] Mode set to: " + config.mode));
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("layer")
                                .then(ClientCommandManager.argument("enabled", BoolArgumentType.bool())
                                        .executes(ctx -> {
                                            config.layerByLayer = BoolArgumentType.getBool(ctx, "enabled");
                                            currentTarget = null;
                                            activeLayerY = Integer.MIN_VALUE;
                                            layerRefreshTicks = 0;
                                            releaseAttack(MinecraftClient.getInstance());
                                            ctx.getSource().sendFeedback(Text.literal(
                                                    "[AutoMine 3x3] Layer-by-layer top-down: " + config.layerByLayer));
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("3x3slot")
                                .then(ClientCommandManager.literal("auto").executes(ctx -> {
                                    config.pickaxe3x3Slot = -1;
                                    ctx.getSource().sendFeedback(Text.literal(
                                            "[AutoMine 3x3] 3x3 pickaxe slot set to AUTO-DETECT."));
                                    return 1;
                                }))
                                .then(ClientCommandManager.argument("slot", IntegerArgumentType.integer(1, 9))
                                        .executes(ctx -> {
                                            int slot1Based = IntegerArgumentType.getInteger(ctx, "slot");
                                            config.pickaxe3x3Slot = slot1Based - 1;
                                            ctx.getSource().sendFeedback(Text.literal(
                                                    "[AutoMine 3x3] 3x3 pickaxe slot locked to hotbar #" + slot1Based));
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("minscore")
                                .then(ClientCommandManager.argument("blocks", IntegerArgumentType.integer(1, 9))
                                        .executes(ctx -> {
                                            config.min3x3Score = IntegerArgumentType.getInteger(ctx, "blocks");
                                            ctx.getSource().sendFeedback(Text.literal(
                                                    "[AutoMine 3x3] Minimum 3x3 score set to: " + config.min3x3Score + "/9"));
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("strictbounds")
                                .then(ClientCommandManager.argument("enabled", BoolArgumentType.bool())
                                        .executes(ctx -> {
                                            config.strictBounds = BoolArgumentType.getBool(ctx, "enabled");
                                            currentTarget = null;
                                            activeLayerY = Integer.MIN_VALUE;
                                            layerRefreshTicks = 0;
                                            releaseAttack(MinecraftClient.getInstance());
                                            ctx.getSource().sendFeedback(Text.literal(
                                                    "[AutoMine 3x3] Strict schematic bounds: " + config.strictBounds));
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("status").executes(ctx -> {
                            MinecraftClient client = MinecraftClient.getInstance();
                            int detected = client.player != null
                                    ? ToolManager.find3x3PickaxeSlot(client.player, config)
                                    : -1;
                            String slotText = detected == -1 ? "None" : ("Hotbar #" + (detected + 1));
                            String layerText = activeLayerY == Integer.MIN_VALUE ? "Done" : ("Y=" + activeLayerY);
                            ctx.getSource().sendFeedback(Text.literal(
                                    "[AutoMine 3x3] Enabled=" + config.enabled
                                            + " | Mode=" + config.mode
                                            + " | LayerByLayer=" + config.layerByLayer
                                            + " (" + layerText + ")"
                                            + " | 3x3 Tool=" + slotText
                                            + " | MinScore=" + config.min3x3Score));
                            return 1;
                        }))
                )
        );
    }

    private void onClientTick(MinecraftClient client) {
        if (client.player == null || client.world == null || client.interactionManager == null) {
            releaseAttack(client);
            return;
        }

        while (toggleKey.wasPressed()) {
            config.enabled = !config.enabled;
            currentTarget = null;
            layerRefreshTicks = 0;
            releaseAttack(client);
            lastHealth = client.player.getHealth();
            client.player.sendMessage(
                    Text.literal("[AutoMine 3x3] " + (config.enabled ? "ON (" + config.mode + ")" : "OFF")),
                    true
            );
        }

        if (!config.enabled) {
            releaseAttack(client);
            lastHealth = client.player.getHealth();
            return;
        }

        // Safety: stop immediately if player took damage
        float currentHealth = client.player.getHealth();
        if (lastHealth > 0 && currentHealth < lastHealth - 0.5f) {
            config.enabled = false;
            currentTarget = null;
            releaseAttack(client);
            client.player.sendMessage(
                    Text.literal("[AutoMine 3x3] Stopped: Player took damage."),
                    false
            );
            lastHealth = currentHealth;
            return;
        }
        lastHealth = currentHealth;

        // Pause safely when a GUI screen is open or player is eating/using an item
        if (client.currentScreen != null || client.player.isUsingItem()) {
            releaseAttack(client);
            return;
        }

        if (cooldownTicks > 0) {
            releaseAttack(client);
            cooldownTicks--;
            return;
        }

        WorldSchematic schematicWorld = SchematicWorldHandler.getSchematicWorld();
        if (schematicWorld == null) {
            releaseAttack(client);
            return;
        }

        schematicBounds.refreshIfNeeded();

        // Refresh the highest unfinished Y layer (strictly top-down)
        if (config.layerByLayer) {
            if (layerRefreshTicks <= 0 || activeLayerY == Integer.MIN_VALUE) {
                int newLayerY = SchematicScanner.findHighestActiveLayerY(
                        client, schematicWorld, schematicBounds, config
                );
                if (activeLayerY != Integer.MIN_VALUE
                        && newLayerY != Integer.MIN_VALUE
                        && newLayerY < activeLayerY) {
                    client.player.sendMessage(
                            Text.literal("[AutoMine] Xong layer Y=" + activeLayerY + " -> xuong Y=" + newLayerY),
                            false
                    );
                }
                activeLayerY = newLayerY;
                layerRefreshTicks = 10;
            } else {
                layerRefreshTicks--;
            }
        }

        // If the previous target block just broke, release click and re-check layer immediately
        if (currentTarget != null && client.world.getBlockState(currentTarget.pos()).isAir()) {
            releaseAttack(client);
            currentTarget = null;
            layerRefreshTicks = 0;
            cooldownTicks = ThreadLocalRandom.current().nextInt(
                    config.minBreakDelayTicks, config.maxBreakDelayTicks + 1
            );
            return;
        }

        // Validate existing target or scan for optimal target on activeLayerY
        if (currentTarget == null || !SchematicScanner.isTargetStillValid(
                client, schematicWorld, schematicBounds, config, currentTarget, activeLayerY)) {
            releaseAttack(client);
            currentTarget = SchematicScanner.findBestTarget(
                    client, schematicWorld, schematicBounds, config, activeLayerY
            );
            if (currentTarget == null) {
                if (config.layerByLayer && ++statusTickCounter >= 15) {
                    statusTickCounter = 0;
                    if (activeLayerY == Integer.MIN_VALUE) {
                        client.player.sendMessage(Text.literal("[AutoMine] Da dao xong toan bo schematic!"), true);
                    } else {
                        client.player.sendMessage(
                                Text.literal("[AutoMine] Layer Y=" + activeLayerY + " chua xong - di chuyen lai gan block con lai"),
                                true
                        );
                    }
                }
                return;
            }
        }

        // Select appropriate tool (3x3 pickaxe for horizontal centers, 1x1 tool for edges)
        BlockState targetState = client.world.getBlockState(currentTarget.pos());
        boolean toolReady = ToolManager.selectToolForTarget(
                client.player, targetState, currentTarget.use3x3(), config
        );
        if (!toolReady) {
            config.enabled = false;
            currentTarget = null;
            releaseAttack(client);
            client.player.sendMessage(
                    Text.literal("[AutoMine 3x3] Stopped: No safe tool with sufficient durability available."),
                    false
            );
            return;
        }

        // Smoothly rotate camera to the exact intended face of the target block
        Vec3d aimPoint = RotationController.getFaceAimPoint(currentTarget.pos(), currentTarget.hitSide());
        boolean aimed = RotationController.rotateSmoothlyTowards(client, client.player, aimPoint, config);

        boolean crosshairLocked = client.crosshairTarget instanceof BlockHitResult hit
                && hit.getBlockPos().equals(currentTarget.pos())
                && hit.getSide() == currentTarget.hitSide();

        if (!aimed || !crosshairLocked) {
            releaseAttack(client);
            return;
        }

        // Show active Y layer, mode & 3x3 score on action bar
        if (++statusTickCounter >= 10) {
            statusTickCounter = 0;
            String modeTag = currentTarget.use3x3()
                    ? ("3x3 CENTER (" + currentTarget.score() + "/9, " + currentTarget.hitSide().asString().toUpperCase(Locale.ROOT) + ")")
                    : "1x1 EDGE";
            client.player.sendMessage(
                    Text.literal("[AutoMine] Y=" + currentTarget.pos().getY() + " | " + modeTag),
                    true
            );
        }

        holdAttack(client);
    }

    private void holdAttack(MinecraftClient client) {
        if (!holdingAttack || !client.options.attackKey.isPressed()) {
            client.options.attackKey.setPressed(true);
            holdingAttack = true;
        }
    }

    private void releaseAttack(MinecraftClient client) {
        if (holdingAttack && client != null && client.options != null) {
            client.options.attackKey.setPressed(false);
            holdingAttack = false;
        }
    }
}
