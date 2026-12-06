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
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Fabric Client Mod for Minecraft 1.21.11
 * Layer-by-layer Litematica autominer with unified toggleable Hub GUI,
 * 3x3 center targeting, auto-walking, vanilla attackKey holding,
 * and orange square outlines for pending layers.
 */
public class LitematicaAutoMiner implements ClientModInitializer {

    private static final KeyBinding.Category MOD_CATEGORY =
            KeyBinding.Category.create(Identifier.of("litematica_automine", "main"));

    private final AutoMineConfig config = new AutoMineConfig();
    private final SchematicBounds schematicBounds = new SchematicBounds();
    private final MovementController movementController = new MovementController();

    private KeyBinding toggleKey;
    private KeyBinding hubKey;
    private SchematicScanner.MiningTarget currentTarget = null;
    private BlockPos currentWalkTarget = null;
    private volatile List<SchematicScanner.PendingLayerBox> pendingLayerBoxes = Collections.emptyList();
    private volatile BlockPos visualTargetPos = null;

    private boolean openHubNextTick = false;
    private boolean holdingAttack = false;
    private int activeLayerY = Integer.MIN_VALUE;
    private int layerRefreshTicks = 0;
    private int renderRefreshTicks = 0;
    private int walkScanTicks = 0;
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

        hubKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.litematica_automine.hub",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_RIGHT_SHIFT,
                MOD_CATEGORY
        ));

        registerCommands();
        LayerOutlineRenderer.register(
                () -> config.renderLayers,
                () -> pendingLayerBoxes,
                () -> visualTargetPos
        );
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    private AutoMineHubScreen createHubScreen(MinecraftClient client) {
        return new AutoMineHubScreen(
                config,
                () -> buildLiveStatusText(client),
                () -> {
                    currentTarget = null;
                    currentWalkTarget = null;
                    layerRefreshTicks = 0;
                    renderRefreshTicks = 0;
                    if (!config.enabled) {
                        visualTargetPos = null;
                        releaseAttack(client);
                        movementController.stop(client);
                    } else if (!config.autoWalk) {
                        movementController.stop(client);
                    }
                },
                () -> rescanSchematicNow(client)
        );
    }

    private String buildLiveStatusText(MinecraftClient client) {
        String layerText = activeLayerY == Integer.MIN_VALUE ? "Done" : ("Y=" + activeLayerY);
        int detected = client.player != null
                ? ToolManager.find3x3PickaxeSlot(client.player, config)
                : -1;
        String toolText = detected == -1 ? "Khong thay" : ("O #" + (detected + 1));
        return "Layer: " + layerText + "  |  Cup 3x3: " + toolText;
    }

    private void rescanSchematicNow(MinecraftClient client) {
        currentTarget = null;
        currentWalkTarget = null;
        activeLayerY = Integer.MIN_VALUE;
        layerRefreshTicks = 0;
        renderRefreshTicks = 0;
        schematicBounds.refreshIfNeeded();
        WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
        if (sw != null && client.player != null && client.world != null) {
            activeLayerY = SchematicScanner.findHighestActiveLayerY(client, sw, schematicBounds, config);
            if (config.renderLayers) {
                pendingLayerBoxes = SchematicScanner.findPendingLayerBoxes(
                        client, sw, schematicBounds, config, activeLayerY
                );
            } else {
                pendingLayerBoxes = Collections.emptyList();
            }
        }
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommandManager.literal("automine")
                        .executes(ctx -> {
                            openHubNextTick = true;
                            return 1;
                        })
                        .then(ClientCommandManager.literal("hub").executes(ctx -> {
                            openHubNextTick = true;
                            return 1;
                        }))
                        .then(ClientCommandManager.literal("start").executes(ctx -> {
                            config.enabled = true;
                            currentTarget = null;
                            currentWalkTarget = null;
                            layerRefreshTicks = 0;
                            ctx.getSource().sendFeedback(Text.literal("[AutoMine 3x3] Started."));
                            return 1;
                        }))
                        .then(ClientCommandManager.literal("stop").executes(ctx -> {
                            stopAll(MinecraftClient.getInstance());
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
                                            currentWalkTarget = null;
                                            activeLayerY = Integer.MIN_VALUE;
                                            layerRefreshTicks = 0;
                                            renderRefreshTicks = 0;
                                            releaseAttack(MinecraftClient.getInstance());
                                            ctx.getSource().sendFeedback(Text.literal(
                                                    "[AutoMine 3x3] Layer-by-layer top-down: " + config.layerByLayer));
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("walk")
                                .then(ClientCommandManager.argument("enabled", BoolArgumentType.bool())
                                        .executes(ctx -> {
                                            config.autoWalk = BoolArgumentType.getBool(ctx, "enabled");
                                            if (!config.autoWalk) {
                                                currentWalkTarget = null;
                                                movementController.stop(MinecraftClient.getInstance());
                                            }
                                            ctx.getSource().sendFeedback(Text.literal(
                                                    "[AutoMine 3x3] Auto-walk: " + config.autoWalk));
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("render")
                                .then(ClientCommandManager.argument("enabled", BoolArgumentType.bool())
                                        .executes(ctx -> {
                                            config.renderLayers = BoolArgumentType.getBool(ctx, "enabled");
                                            renderRefreshTicks = 0;
                                            ctx.getSource().sendFeedback(Text.literal(
                                                    "[AutoMine 3x3] Orange layer render: " + config.renderLayers));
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
                                            currentWalkTarget = null;
                                            activeLayerY = Integer.MIN_VALUE;
                                            layerRefreshTicks = 0;
                                            renderRefreshTicks = 0;
                                            releaseAttack(MinecraftClient.getInstance());
                                            ctx.getSource().sendFeedback(Text.literal(
                                                    "[AutoMine 3x3] Strict schematic bounds: " + config.strictBounds));
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("status").executes(ctx -> {
                            MinecraftClient client = MinecraftClient.getInstance();
                            ctx.getSource().sendFeedback(Text.literal(
                                    "[AutoMine 3x3] Enabled=" + config.enabled
                                            + " | Mode=" + config.mode
                                            + " | " + buildLiveStatusText(client)
                                            + " | Walk=" + config.autoWalk
                                            + " | Render=" + config.renderLayers));
                            return 1;
                        }))
                )
        );
    }

    private void onClientTick(MinecraftClient client) {
        if (client.player == null || client.world == null || client.interactionManager == null) {
            releaseAttack(client);
            movementController.stop(client);
            pendingLayerBoxes = Collections.emptyList();
            visualTargetPos = null;
            return;
        }

        // Open Hub triggered by /automine or /automine hub (after chat screen closes)
        if (openHubNextTick) {
            openHubNextTick = false;
            releaseAttack(client);
            movementController.stop(client);
            client.setScreen(createHubScreen(client));
            return;
        }

        // Open Hub directly via Right Shift
        while (hubKey.wasPressed()) {
            if (client.currentScreen == null) {
                releaseAttack(client);
                movementController.stop(client);
                client.setScreen(createHubScreen(client));
                return;
            }
        }

        WorldSchematic schematicWorld = SchematicWorldHandler.getSchematicWorld();
        if (schematicWorld != null) {
            schematicBounds.refreshIfNeeded();
        }

        // Keep orange layer overlay updated even while Hub is open or AutoMine is off
        if (config.renderLayers && schematicWorld != null) {
            if (renderRefreshTicks <= 0) {
                if (activeLayerY == Integer.MIN_VALUE || !config.enabled) {
                    activeLayerY = SchematicScanner.findHighestActiveLayerY(
                            client, schematicWorld, schematicBounds, config
                    );
                }
                pendingLayerBoxes = SchematicScanner.findPendingLayerBoxes(
                        client, schematicWorld, schematicBounds, config, activeLayerY
                );
                renderRefreshTicks = 15;
            } else {
                renderRefreshTicks--;
            }
        } else {
            pendingLayerBoxes = Collections.emptyList();
        }

        while (toggleKey.wasPressed()) {
            config.enabled = !config.enabled;
            currentTarget = null;
            currentWalkTarget = null;
            layerRefreshTicks = 0;
            renderRefreshTicks = 0;
            releaseAttack(client);
            movementController.stop(client);
            lastHealth = client.player.getHealth();
            client.player.sendMessage(
                    Text.literal("[AutoMine 3x3] " + (config.enabled ? "ON (" + config.mode + ")" : "OFF")),
                    true
            );
        }

        if (!config.enabled) {
            releaseAttack(client);
            movementController.stop(client);
            visualTargetPos = null;
            lastHealth = client.player.getHealth();
            return;
        }

        // Safety: stop immediately if player took damage
        float currentHealth = client.player.getHealth();
        if (lastHealth > 0 && currentHealth < lastHealth - 0.5f) {
            stopAll(client);
            client.player.sendMessage(
                    Text.literal("[AutoMine 3x3] Stopped: Player took damage."),
                    false
            );
            lastHealth = currentHealth;
            return;
        }
        lastHealth = currentHealth;

        // Pause safely when a GUI screen (including the Hub) is open or player is eating
        if (client.currentScreen != null || client.player.isUsingItem()) {
            releaseAttack(client);
            movementController.stop(client);
            return;
        }

        if (schematicWorld == null) {
            releaseAttack(client);
            movementController.stop(client);
            visualTargetPos = null;
            return;
        }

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
                    renderRefreshTicks = 0;
                }
                activeLayerY = newLayerY;
                layerRefreshTicks = 10;
            } else {
                layerRefreshTicks--;
            }
        }

        if (cooldownTicks > 0) {
            releaseAttack(client);
            cooldownTicks--;
            return;
        }

        // If the previous target block just broke, release click and re-check immediately
        if (currentTarget != null && client.world.getBlockState(currentTarget.pos()).isAir()) {
            releaseAttack(client);
            currentTarget = null;
            layerRefreshTicks = 0;
            renderRefreshTicks = 0;
            cooldownTicks = ThreadLocalRandom.current().nextInt(
                    config.minBreakDelayTicks, config.maxBreakDelayTicks + 1
            );
            return;
        }

        // Validate existing reachable target or scan for a reachable target on activeLayerY
        if (currentTarget == null || !SchematicScanner.isTargetStillValid(
                client, schematicWorld, schematicBounds, config, currentTarget, activeLayerY)) {
            releaseAttack(client);
            currentTarget = SchematicScanner.findBestTarget(
                    client, schematicWorld, schematicBounds, config, activeLayerY
            );
        }

        // Nothing within reach -> auto-walk toward the nearest block needing clearing
        if (currentTarget == null) {
            if (config.layerByLayer && activeLayerY == Integer.MIN_VALUE) {
                movementController.stop(client);
                visualTargetPos = null;
                if (++statusTickCounter >= 20) {
                    statusTickCounter = 0;
                    client.player.sendMessage(Text.literal("[AutoMine] Da dao xong toan bo schematic!"), true);
                }
                return;
            }

            if (config.autoWalk) {
                if (currentWalkTarget == null
                        || walkScanTicks <= 0
                        || !Area3x3Calculator.needsClearing(client, schematicWorld, currentWalkTarget, schematicBounds, config)
                        || (config.layerByLayer && currentWalkTarget.getY() != activeLayerY)) {
                    currentWalkTarget = SchematicScanner.findNearestWalkTarget(
                            client, schematicWorld, schematicBounds, config, activeLayerY
                    );
                    walkScanTicks = 15;
                } else {
                    walkScanTicks--;
                }

                visualTargetPos = currentWalkTarget;

                if (currentWalkTarget != null) {
                    MovementController.MoveResult moveResult =
                            movementController.walkTowards(client, currentWalkTarget, config);

                    if (++statusTickCounter >= 12) {
                        statusTickCounter = 0;
                        if (moveResult == MovementController.MoveResult.BLOCKED_HAZARD) {
                            client.player.sendMessage(
                                    Text.literal("[AutoMine] Dung lai: Co vuc sau hoac lava phia truoc (Y=" + activeLayerY + ")"),
                                    true
                            );
                        } else {
                            client.player.sendMessage(
                                    Text.literal("[AutoMine] Dang di chuyen toi (" + currentWalkTarget.getX()
                                            + ", " + currentWalkTarget.getY()
                                            + ", " + currentWalkTarget.getZ() + ")"),
                                    true
                            );
                        }
                    }
                    return;
                }
            }

            movementController.stop(client);
            visualTargetPos = null;
            if (config.layerByLayer && ++statusTickCounter >= 15) {
                statusTickCounter = 0;
                client.player.sendMessage(
                        Text.literal("[AutoMine] Layer Y=" + activeLayerY + " chua xong - hay di toi gan hon"),
                        true
                );
            }
            return;
        }

        // Target is within reach -> stop walking and mine steadily
        movementController.stop(client);
        currentWalkTarget = null;
        visualTargetPos = currentTarget.pos();

        BlockState targetState = client.world.getBlockState(currentTarget.pos());
        boolean toolReady = ToolManager.selectToolForTarget(
                client.player, targetState, currentTarget.use3x3(), config
        );
        if (!toolReady) {
            stopAll(client);
            client.player.sendMessage(
                    Text.literal("[AutoMine 3x3] Stopped: No safe tool with sufficient durability available."),
                    false
            );
            return;
        }

        Vec3d aimPoint = RotationController.getFaceAimPoint(currentTarget.pos(), currentTarget.hitSide());
        boolean aimed = RotationController.rotateSmoothlyTowards(client, client.player, aimPoint, config);

        boolean crosshairLocked = client.crosshairTarget instanceof BlockHitResult hit
                && hit.getBlockPos().equals(currentTarget.pos())
                && hit.getSide() == currentTarget.hitSide();

        if (!aimed || !crosshairLocked) {
            releaseAttack(client);
            return;
        }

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

    private void stopAll(MinecraftClient client) {
        config.enabled = false;
        currentTarget = null;
        currentWalkTarget = null;
        visualTargetPos = null;
        releaseAttack(client);
        movementController.stop(client);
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
