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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Fabric Client Mod for Minecraft 1.21.11
 * Hard-locked inside active Litematica regions (Schematic Placement or Area Selection),
 * prioritizes 3x3 grid centers, auto-walks into the region, and renders orange layer outlines.
 */
public class LitematicaAutoMiner implements ClientModInitializer {

    private static final KeyBinding.Category MOD_CATEGORY =
            KeyBinding.Category.create(Identifier.of("litematica_automine", "main"));

    private static final int MAX_STUCK_MINE_TICKS = 160;
    private static final long SKIP_MINE_DURATION_MS = 30_000L;
    private static final long SKIP_WALK_DURATION_MS = 12_000L;

    private final AutoMineConfig config = new AutoMineConfig();
    private final SchematicBounds schematicBounds = new SchematicBounds();
    private final MovementController movementController = new MovementController();
    private final Map<BlockPos, Long> skippedBlocks = new HashMap<>();

    private KeyBinding toggleKey;
    private KeyBinding hubKey;
    private SchematicScanner.MiningTarget currentTarget = null;
    private BlockPos currentWalkTarget = null;
    private boolean walkingTo3x3Center = false;
    private volatile List<SchematicScanner.PendingLayerBox> pendingLayerBoxes = Collections.emptyList();
    private volatile BlockPos visualTargetPos = null;

    private boolean openHubNextTick = false;
    private boolean holdingAttack = false;
    private int activeLayerY = Integer.MIN_VALUE;
    private int activeLayerRemaining = 0;
    private int totalLayersRemaining = 0;
    private int maxLayerYOverride = Integer.MAX_VALUE;

    private BlockPos miningPosTracker = null;
    private int miningStuckTicks = 0;
    private int arrivedNoSightTicks = 0;
    private int scanRefreshTicks = 0;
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
                    config.strictBounds = true;
                    currentTarget = null;
                    currentWalkTarget = null;
                    walkingTo3x3Center = false;
                    scanRefreshTicks = 0;
                    resetStuckTracker();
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
        if (!schematicBounds.hasBounds()) {
            return "Chua thay khung Litematica (bat Placement/Area)";
        }
        String layerText = activeLayerY == Integer.MIN_VALUE
                ? "Xong"
                : ("Y=" + activeLayerY + " (con " + activeLayerRemaining + ")");
        int detected = client.player != null
                ? ToolManager.find3x3PickaxeSlot(client.player, config)
                : -1;
        String toolText = detected == -1 ? "Khong thay" : ("O #" + (detected + 1));
        String src = schematicBounds.getSourceType() == SchematicBounds.SourceType.SELECTION ? "Area" : "Sch";
        return src + " " + layerText + " | 3x3: " + toolText;
    }

    private void rescanSchematicNow(MinecraftClient client) {
        skippedBlocks.clear();
        currentTarget = null;
        currentWalkTarget = null;
        walkingTo3x3Center = false;
        resetStuckTracker();
        scanRefreshTicks = 0;
        schematicBounds.forceRefresh();
        WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
        refreshLayerState(client, sw, false);
    }

    private void refreshLayerState(MinecraftClient client, WorldSchematic schematicWorld, boolean announceTransition) {
        int previousLayerY = activeLayerY;
        SchematicScanner.LayerScanResult scan = SchematicScanner.scanLayers(
                client, schematicWorld, schematicBounds, config, maxLayerYOverride, skippedBlocks.keySet()
        );

        activeLayerY = scan.activeLayerY();
        activeLayerRemaining = scan.activeLayerRemaining();
        totalLayersRemaining = scan.totalLayersRemaining();
        pendingLayerBoxes = config.renderLayers ? scan.pendingLayers() : Collections.emptyList();

        if (announceTransition
                && config.layerByLayer
                && previousLayerY != Integer.MIN_VALUE
                && activeLayerY != Integer.MIN_VALUE
                && activeLayerY < previousLayerY
                && client.player != null) {
            client.player.sendMessage(
                    Text.literal("[AutoMine] Xong 100% layer Y=" + previousLayerY
                            + " -> Xuong layer Y=" + activeLayerY
                            + " (con " + activeLayerRemaining + " block)"),
                    false
            );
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
                            walkingTo3x3Center = false;
                            scanRefreshTicks = 0;
                            resetStuckTracker();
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
                                            currentWalkTarget = null;
                                            releaseAttack(MinecraftClient.getInstance());
                                            ctx.getSource().sendFeedback(Text.literal(
                                                    "[AutoMine 3x3] Mode set to: " + config.mode));
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("layer")
                                .then(ClientCommandManager.literal("here").executes(ctx -> {
                                    MinecraftClient client = MinecraftClient.getInstance();
                                    if (client.player == null) {
                                        return 0;
                                    }
                                    maxLayerYOverride = client.player.getBlockY();
                                    config.layerByLayer = true;
                                    rescanSchematicNow(client);
                                    ctx.getSource().sendFeedback(Text.literal(
                                            "[AutoMine] Bat dau dao tung layer tu Y=" + maxLayerYOverride + " tro xuong."));
                                    return 1;
                                }))
                                .then(ClientCommandManager.literal("reset").executes(ctx -> {
                                    maxLayerYOverride = Integer.MAX_VALUE;
                                    rescanSchematicNow(MinecraftClient.getInstance());
                                    ctx.getSource().sendFeedback(Text.literal(
                                            "[AutoMine] Da dat lai quet tu layer cao nhat cua khung Litematica."));
                                    return 1;
                                }))
                                .then(ClientCommandManager.literal("top")
                                        .then(ClientCommandManager.argument("y", IntegerArgumentType.integer(-64, 320))
                                                .executes(ctx -> {
                                                    maxLayerYOverride = IntegerArgumentType.getInteger(ctx, "y");
                                                    config.layerByLayer = true;
                                                    rescanSchematicNow(MinecraftClient.getInstance());
                                                    ctx.getSource().sendFeedback(Text.literal(
                                                            "[AutoMine] Khoa tran layer bat dau tu Y=" + maxLayerYOverride));
                                                    return 1;
                                                })))
                                .then(ClientCommandManager.argument("enabled", BoolArgumentType.bool())
                                        .executes(ctx -> {
                                            config.layerByLayer = BoolArgumentType.getBool(ctx, "enabled");
                                            rescanSchematicNow(MinecraftClient.getInstance());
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
                                                walkingTo3x3Center = false;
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
                                            scanRefreshTicks = 0;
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
                                            config.strictBounds = true;
                                            rescanSchematicNow(MinecraftClient.getInstance());
                                            releaseAttack(MinecraftClient.getInstance());
                                            ctx.getSource().sendFeedback(Text.literal(
                                                    "[AutoMine 3x3] Khoa khung Litematica luon bat de khong dao ra ngoai."));
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("status").executes(ctx -> {
                            MinecraftClient client = MinecraftClient.getInstance();
                            schematicBounds.forceRefresh();
                            ctx.getSource().sendFeedback(Text.literal(
                                    "[AutoMine 3x3] Enabled=" + config.enabled
                                            + " | Mode=" + config.mode
                                            + " | Khung=" + schematicBounds.getDebugSummary()
                                            + " | " + buildLiveStatusText(client)
                                            + " | Con " + totalLayersRemaining + " layer"));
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

        // Always lock strictBounds so AutoMine can NEVER mine blocks outside Litematica
        config.strictBounds = true;

        long now = System.currentTimeMillis();
        if (!skippedBlocks.isEmpty()) {
            skippedBlocks.entrySet().removeIf(entry -> entry.getValue() <= now);
        }

        if (openHubNextTick) {
            openHubNextTick = false;
            releaseAttack(client);
            movementController.stop(client);
            client.setScreen(createHubScreen(client));
            return;
        }

        while (hubKey.wasPressed()) {
            if (client.currentScreen == null) {
                releaseAttack(client);
                movementController.stop(client);
                client.setScreen(createHubScreen(client));
                return;
            }
        }

        // Always refresh Litematica bounds (supports both Schematic Placement and Area Selection)
        schematicBounds.refreshIfNeeded();
        WorldSchematic schematicWorld = SchematicWorldHandler.getSchematicWorld();

        if (schematicBounds.hasBounds()) {
            if (scanRefreshTicks <= 0) {
                refreshLayerState(client, schematicWorld, config.enabled);
                scanRefreshTicks = config.enabled ? 8 : 15;
            } else {
                scanRefreshTicks--;
            }
        } else {
            pendingLayerBoxes = Collections.emptyList();
            activeLayerY = Integer.MIN_VALUE;
            activeLayerRemaining = 0;
            totalLayersRemaining = 0;
        }

        while (toggleKey.wasPressed()) {
            config.enabled = !config.enabled;
            currentTarget = null;
            currentWalkTarget = null;
            walkingTo3x3Center = false;
            scanRefreshTicks = 0;
            resetStuckTracker();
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

        if (client.currentScreen != null || client.player.isUsingItem()) {
            releaseAttack(client);
            movementController.stop(client);
            return;
        }

        // Hard requirement: must have an active Litematica bounding box
        if (!schematicBounds.hasBounds()) {
            releaseAttack(client);
            movementController.stop(client);
            visualTargetPos = null;
            if (++statusTickCounter >= 20) {
                statusTickCounter = 0;
                client.player.sendMessage(
                        Text.literal("[AutoMine] Khong tim thay khung Litematica (hay bat Schematic Placement hoac Area Selection)!"),
                        true
                );
            }
            return;
        }

        if (cooldownTicks > 0) {
            releaseAttack(client);
            cooldownTicks--;
            return;
        }

        if (currentTarget != null && client.world.getBlockState(currentTarget.pos()).isAir()) {
            releaseAttack(client);
            currentTarget = null;
            resetStuckTracker();
            refreshLayerState(client, schematicWorld, true);
            scanRefreshTicks = 6;
            cooldownTicks = ThreadLocalRandom.current().nextInt(
                    config.minBreakDelayTicks, config.maxBreakDelayTicks + 1
            );
            return;
        }

        boolean has3x3Pick = ToolManager.find3x3PickaxeSlot(client.player, config) != -1;
        boolean allow3x3 = has3x3Pick && config.mode != AutoMineConfig.MineMode.FORCE_1X1;

        if (currentTarget != null && !SchematicScanner.isTargetStillValid(
                client, schematicWorld, schematicBounds, config, currentTarget, activeLayerY, skippedBlocks.keySet())) {
            releaseAttack(client);
            currentTarget = null;
            resetStuckTracker();
        }

        // PHASE 1: Reachable 3x3 centers strictly inside Litematica bounds
        if (currentTarget == null && allow3x3) {
            currentTarget = SchematicScanner.findBestTarget(
                    client, schematicWorld, schematicBounds, config, activeLayerY, skippedBlocks.keySet(), false
            );
        }

        // No reachable 3x3 center -> walk toward the Litematica region (NEVER mine outside!)
        if (currentTarget == null) {
            if (config.layerByLayer && activeLayerY == Integer.MIN_VALUE) {
                movementController.stop(client);
                visualTargetPos = null;
                if (++statusTickCounter >= 20) {
                    statusTickCounter = 0;
                    client.player.sendMessage(Text.literal("[AutoMine] Da dao xong 100% khung Litematica!"), true);
                }
                return;
            }

            double eyeDiffY = (activeLayerY + 0.5) - client.player.getEyePos().y;
            if (config.layerByLayer && Math.abs(eyeDiffY) > config.maxReach + 1.0) {
                movementController.stop(client);
                visualTargetPos = null;
                if (++statusTickCounter >= 15) {
                    statusTickCounter = 0;
                    String dir = eyeDiffY > 0 ? "cao hon" : "thap hon";
                    client.player.sendMessage(
                            Text.literal("[AutoMine] Layer Y=" + activeLayerY + " (con " + activeLayerRemaining
                                    + ") dang " + dir + " tam voi - hay len/xuong hoac go /automine layer here"),
                            true
                    );
                }
                return;
            }

            if (allow3x3 && config.autoWalk) {
                if (!walkingTo3x3Center
                        || currentWalkTarget == null
                        || walkScanTicks <= 0
                        || skippedBlocks.containsKey(currentWalkTarget)
                        || !SchematicScanner.isMineableBlock(client, schematicWorld, currentWalkTarget, schematicBounds, config)
                        || (config.layerByLayer && currentWalkTarget.getY() != activeLayerY)) {
                    BlockPos next3x3Center = SchematicScanner.findNearest3x3CenterWalkTarget(
                            client, schematicWorld, schematicBounds, config, activeLayerY, skippedBlocks.keySet()
                    );
                    if (next3x3Center != null) {
                        if (!next3x3Center.equals(currentWalkTarget)) {
                            arrivedNoSightTicks = 0;
                            movementController.resetStuck();
                        }
                        currentWalkTarget = next3x3Center;
                        walkingTo3x3Center = true;
                        walkScanTicks = 12;
                    } else {
                        walkingTo3x3Center = false;
                        currentWalkTarget = null;
                    }
                } else {
                    walkScanTicks--;
                }

                if (walkingTo3x3Center && currentWalkTarget != null) {
                    handleAutoWalk(client, true);
                    return;
                }
            }

            // PHASE 2: 1x1 cleanup strictly inside Litematica bounds after 3x3 centers are done
            if (config.mode != AutoMineConfig.MineMode.FORCE_3X3) {
                currentTarget = SchematicScanner.findBestTarget(
                        client, schematicWorld, schematicBounds, config, activeLayerY, skippedBlocks.keySet(), true
                );
            }

            if (currentTarget == null) {
                if (config.autoWalk && config.mode != AutoMineConfig.MineMode.FORCE_3X3) {
                    if (walkingTo3x3Center
                            || currentWalkTarget == null
                            || walkScanTicks <= 0
                            || skippedBlocks.containsKey(currentWalkTarget)
                            || !SchematicScanner.isMineableBlock(client, schematicWorld, currentWalkTarget, schematicBounds, config)
                            || (config.layerByLayer && currentWalkTarget.getY() != activeLayerY)) {
                        BlockPos next1x1 = SchematicScanner.findNearest1x1WalkTarget(
                                client, schematicWorld, schematicBounds, config, activeLayerY, skippedBlocks.keySet()
                        );
                        if (next1x1 != null && !next1x1.equals(currentWalkTarget)) {
                            arrivedNoSightTicks = 0;
                            movementController.resetStuck();
                        }
                        currentWalkTarget = next1x1;
                        walkingTo3x3Center = false;
                        walkScanTicks = 12;
                    } else {
                        walkScanTicks--;
                    }

                    if (currentWalkTarget != null) {
                        handleAutoWalk(client, false);
                        return;
                    }
                }

                movementController.stop(client);
                visualTargetPos = null;
                if (++statusTickCounter >= 15) {
                    statusTickCounter = 0;
                    if (!has3x3Pick && config.mode == AutoMineConfig.MineMode.FORCE_3X3) {
                        client.player.sendMessage(
                                Text.literal("[AutoMine] Khong tim thay cup 3x3 - hay chon O Cup 3x3 trong Hub (Right Shift)"),
                                true
                        );
                    } else {
                        client.player.sendMessage(
                                Text.literal("[AutoMine] Layer Y=" + activeLayerY + " con " + activeLayerRemaining
                                        + " block trong khung - hay di chuyen lai gan khung"),
                                true
                        );
                    }
                }
                return;
            }
        }

        // Target locked strictly inside Litematica bounds -> stop walking and mine
        movementController.stop(client);
        currentWalkTarget = null;
        walkingTo3x3Center = false;
        arrivedNoSightTicks = 0;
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

        if (!currentTarget.pos().equals(miningPosTracker)) {
            miningPosTracker = currentTarget.pos();
            miningStuckTicks = 0;
        } else {
            miningStuckTicks++;
            if (miningStuckTicks >= MAX_STUCK_MINE_TICKS) {
                BlockPos stuckPos = currentTarget.pos();
                skippedBlocks.put(stuckPos, System.currentTimeMillis() + SKIP_MINE_DURATION_MS);
                releaseAttack(client);
                currentTarget = null;
                resetStuckTracker();
                scanRefreshTicks = 0;
                client.player.sendMessage(
                        Text.literal("[AutoMine] Tam bo qua block khong vo tai ("
                                + stuckPos.getX() + ", " + stuckPos.getY() + ", " + stuckPos.getZ() + ")"),
                        false
                );
                return;
            }
        }

        if (++statusTickCounter >= 10) {
            statusTickCounter = 0;
            String modeTag = currentTarget.use3x3()
                    ? ("TAM 3x3 (" + currentTarget.score() + "/9, " + currentTarget.hitSide().asString().toUpperCase(Locale.ROOT) + ")")
                    : "TIA VIEN 1x1";
            client.player.sendMessage(
                    Text.literal("[AutoMine] Layer Y=" + currentTarget.pos().getY()
                            + " (con " + activeLayerRemaining + ") | " + modeTag),
                    true
            );
        }

        holdAttack(client);
    }

    private void handleAutoWalk(MinecraftClient client, boolean is3x3Center) {
        visualTargetPos = currentWalkTarget;
        double desiredStop = arrivedNoSightTicks > 6 ? 1.25 : config.walkStopDistance;
        MovementController.MoveResult moveResult =
                movementController.walkTowards(client, currentWalkTarget, config, desiredStop);

        if (moveResult == MovementController.MoveResult.STUCK) {
            skippedBlocks.put(currentWalkTarget, System.currentTimeMillis() + SKIP_WALK_DURATION_MS);
            currentWalkTarget = null;
            walkingTo3x3Center = false;
            arrivedNoSightTicks = 0;
            walkScanTicks = 0;
            return;
        }

        if (moveResult == MovementController.MoveResult.ARRIVED) {
            arrivedNoSightTicks++;
            if (arrivedNoSightTicks >= 28) {
                skippedBlocks.put(currentWalkTarget, System.currentTimeMillis() + SKIP_WALK_DURATION_MS);
                currentWalkTarget = null;
                walkingTo3x3Center = false;
                arrivedNoSightTicks = 0;
                walkScanTicks = 0;
                return;
            }
        } else {
            arrivedNoSightTicks = 0;
        }

        if (++statusTickCounter >= 12) {
            statusTickCounter = 0;
            String targetType = is3x3Center ? "tam 3x3" : "vien 1x1";
            if (moveResult == MovementController.MoveResult.BLOCKED_HAZARD) {
                client.player.sendMessage(
                        Text.literal("[AutoMine] Layer Y=" + activeLayerY + " | Dung truoc vuc sau/lava"),
                        true
                );
            } else {
                client.player.sendMessage(
                        Text.literal("[AutoMine] Layer Y=" + activeLayerY + " | Di toi " + targetType
                                + " (" + currentWalkTarget.getX() + ", " + currentWalkTarget.getZ() + ")"),
                        true
                );
            }
        }
    }

    private void resetStuckTracker() {
        miningPosTracker = null;
        miningStuckTicks = 0;
        arrivedNoSightTicks = 0;
    }

    private void stopAll(MinecraftClient client) {
        config.enabled = false;
        currentTarget = null;
        currentWalkTarget = null;
        walkingTo3x3Center = false;
        visualTargetPos = null;
        resetStuckTracker();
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
