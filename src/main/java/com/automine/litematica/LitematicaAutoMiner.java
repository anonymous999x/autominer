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
import net.minecraft.util.math.Direction;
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
 * 3x3 mode always mines 1 block deep (Direction.UP) following concentric square rings
 * straight along the predefined Litematica frame until the layer is 100% cleared,
 * then automatically drops down 1 block to mine the next layer.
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
    private volatile List<SchematicScanner.PendingLayerBox> pendingLayerBoxes = Collections.emptyList();
    private volatile BlockPos visualTargetPos = null;

    // Concentric square-ring route state for the active layer
    private List<SchematicScanner.RoutePoint> squareRoute = Collections.emptyList();
    private int squareRouteLayerY = Integer.MIN_VALUE;
    private int routeIndex = -1;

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
                    resetRoute();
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

    private void resetRoute() {
        squareRoute = Collections.emptyList();
        squareRouteLayerY = Integer.MIN_VALUE;
        routeIndex = -1;
    }

    private void rescanSchematicNow(MinecraftClient client) {
        skippedBlocks.clear();
        currentTarget = null;
        currentWalkTarget = null;
        resetRoute();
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

        if (activeLayerY != squareRouteLayerY) {
            resetRoute();
        }

        if (announceTransition
                && config.layerByLayer
                && previousLayerY != Integer.MIN_VALUE
                && activeLayerY != Integer.MIN_VALUE
                && activeLayerY < previousLayerY
                && client.player != null) {
            client.player.sendMessage(
                    Text.literal("[AutoMine] Xong 100% layer Y=" + previousLayerY
                            + " -> Xuong 1 o dao layer Y=" + activeLayerY
                            + " (con " + activeLayerRemaining + ")"),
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
                            resetRoute();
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
                                            rescanSchematicNow(MinecraftClient.getInstance());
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
                                    // Start at 1 block below feet (the floor you stand on)
                                    maxLayerYOverride = client.player.getBlockY() - 1;
                                    config.layerByLayer = true;
                                    rescanSchematicNow(client);
                                    ctx.getSource().sendFeedback(Text.literal(
                                            "[AutoMine] Bat dau dao xuong 1 o tu layer Y=" + maxLayerYOverride + " tro xuong."));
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
            resetRoute();
        }

        while (toggleKey.wasPressed()) {
            config.enabled = !config.enabled;
            currentTarget = null;
            currentWalkTarget = null;
            resetRoute();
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

        // Wait cleanly while stepping down 1 block into the newly cleared floor
        if (!client.player.isOnGround() && currentTarget == null) {
            releaseAttack(client);
            return;
        }

        // Target block just broke -> release click, advance route, and refresh layer immediately
        if (currentTarget != null && client.world.getBlockState(currentTarget.pos()).isAir()) {
            releaseAttack(client);
            boolean was3x3 = currentTarget.use3x3();
            currentTarget = null;
            resetStuckTracker();
            if (was3x3 && routeIndex >= 0) {
                routeIndex++;
            }
            refreshLayerState(client, schematicWorld, true);
            scanRefreshTicks = 6;
            cooldownTicks = ThreadLocalRandom.current().nextInt(
                    config.minBreakDelayTicks, config.maxBreakDelayTicks + 1
            );
            return;
        }

        if (activeLayerY == Integer.MIN_VALUE) {
            releaseAttack(client);
            movementController.stop(client);
            visualTargetPos = null;
            if (++statusTickCounter >= 20) {
                statusTickCounter = 0;
                client.player.sendMessage(Text.literal("[AutoMine] Da dao xong 100% khung Litematica!"), true);
            }
            return;
        }

        boolean has3x3Pick = ToolManager.find3x3PickaxeSlot(client.player, config) != -1;
        boolean allow3x3 = has3x3Pick && config.mode != AutoMineConfig.MineMode.FORCE_1X1;
        int minScoreNeeded = (config.mode == AutoMineConfig.MineMode.FORCE_3X3) ? 1 : config.min3x3Score;

        // Validate current target
        if (currentTarget != null && !SchematicScanner.isTargetStillValid(
                client, schematicWorld, schematicBounds, config, currentTarget, activeLayerY, skippedBlocks.keySet())) {
            releaseAttack(client);
            currentTarget = null;
            resetStuckTracker();
        }

        // PHASE 1: Square-ring 1-block-deep 3x3 mining (always Direction.UP along the Litematica frame)
        if (currentTarget == null && allow3x3) {
            if (squareRouteLayerY != activeLayerY || squareRoute.isEmpty()) {
                squareRoute = SchematicScanner.buildSquare3x3Route(schematicBounds.getBoxes(), activeLayerY);
                squareRouteLayerY = activeLayerY;
                routeIndex = SchematicScanner.findStartingRouteIndex(
                        client, schematicWorld, schematicBounds, config,
                        squareRoute, skippedBlocks.keySet(), minScoreNeeded
                );
            } else {
                routeIndex = SchematicScanner.findNextRouteIndex(
                        client, schematicWorld, schematicBounds, config,
                        squareRoute, routeIndex, skippedBlocks.keySet(), minScoreNeeded
                );
            }

            if (routeIndex >= 0 && routeIndex < squareRoute.size()) {
                SchematicScanner.RoutePoint wp = squareRoute.get(routeIndex);
                BlockPos targetCenter = wp.pos();

                // Check eye elevation: player must be above activeLayerY's top face to mine downward 1 block
                if (client.player.getEyePos().y <= activeLayerY + 1.05) {
                    releaseAttack(client);
                    movementController.stop(client);
                    visualTargetPos = targetCenter;
                    if (++statusTickCounter >= 15) {
                        statusTickCounter = 0;
                        client.player.sendMessage(
                                Text.literal("[AutoMine] Layer Y=" + activeLayerY
                                        + " dang cao hon tam mat - hay len tren hoac go /automine layer here"),
                                true
                        );
                    }
                    return;
                }

                if (config.autoWalk) {
                    boolean canHitNow = RotationController.canSeeFace(
                            client, targetCenter, Direction.UP, config.maxReach
                    );
                    if (canHitNow) {
                        int score = SchematicScanner.evaluateHorizontal3x3Score(
                                client, schematicWorld, targetCenter, schematicBounds, config
                        );
                        if (score >= minScoreNeeded) {
                            currentTarget = new SchematicScanner.MiningTarget(targetCenter, Direction.UP, true, score);
                        }
                    } else {
                        // Walk straight along the square frame to this 3x3 center
                        if (!targetCenter.equals(currentWalkTarget)) {
                            arrivedNoSightTicks = 0;
                            movementController.resetStuck();
                        }
                        currentWalkTarget = targetCenter;
                        handleAutoWalk(client, true, wp.ring());
                        return;
                    }
                } else {
                    // Manual walking mode: mine visible 3x3 UP centers in front of the player
                    currentTarget = SchematicScanner.findBestFrontHorizontal3x3(
                            client, schematicWorld, schematicBounds, config,
                            activeLayerY, skippedBlocks.keySet(), minScoreNeeded
                    );
                    if (currentTarget == null) {
                        visualTargetPos = targetCenter;
                        if (++statusTickCounter >= 15) {
                            statusTickCounter = 0;
                            client.player.sendMessage(
                                    Text.literal("[AutoMine] Layer Y=" + activeLayerY
                                            + " | Di toi tam 3x3 (" + targetCenter.getX() + ", " + targetCenter.getZ() + ")"),
                                    true
                            );
                        }
                        return;
                    }
                }
            }
        }

        // PHASE 2: 1x1 cleanup on activeLayerY ONLY after all 3x3 square rings on this layer are done
        if (currentTarget == null && config.mode != AutoMineConfig.MineMode.FORCE_3X3) {
            currentTarget = SchematicScanner.findBest1x1Target(
                    client, schematicWorld, schematicBounds, config,
                    activeLayerY, skippedBlocks.keySet(), !config.autoWalk
            );

            if (currentTarget == null && config.autoWalk) {
                if (currentWalkTarget == null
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
                    walkScanTicks = 12;
                } else {
                    walkScanTicks--;
                }

                if (currentWalkTarget != null) {
                    handleAutoWalk(client, false, 0);
                    return;
                }
            }
        }

        if (currentTarget == null) {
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
                            Text.literal("[AutoMine] Layer Y=" + activeLayerY + " con " + activeLayerRemaining + " - dang doi vi tri"),
                            true
                    );
                }
            }
            return;
        }

        // Target locked -> stop walking and mine steadily
        movementController.stop(client);
        currentWalkTarget = null;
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
                    ? ("3x3 DUOI 1 O (" + currentTarget.score() + "/9, VONG #" + (getCurrentRing() + 1) + ")")
                    : "TIA VIEN 1x1";
            client.player.sendMessage(
                    Text.literal("[AutoMine] Layer Y=" + currentTarget.pos().getY()
                            + " (con " + activeLayerRemaining + ") | " + modeTag),
                    true
            );
        }

        holdAttack(client);
    }

    private int getCurrentRing() {
        if (routeIndex >= 0 && routeIndex < squareRoute.size()) {
            return squareRoute.get(routeIndex).ring();
        }
        return 0;
    }

    private void handleAutoWalk(MinecraftClient client, boolean is3x3Center, int ring) {
        visualTargetPos = currentWalkTarget;
        double desiredStop = arrivedNoSightTicks > 6 ? 0.45 : Math.min(config.walkStopDistance, 2.2);
        MovementController.MoveResult moveResult =
                movementController.walkTowards(client, currentWalkTarget, config, desiredStop);

        if (moveResult == MovementController.MoveResult.STUCK) {
            skippedBlocks.put(currentWalkTarget, System.currentTimeMillis() + SKIP_WALK_DURATION_MS);
            currentWalkTarget = null;
            arrivedNoSightTicks = 0;
            walkScanTicks = 0;
            if (is3x3Center && routeIndex >= 0) {
                routeIndex++;
            }
            return;
        }

        if (moveResult == MovementController.MoveResult.ARRIVED) {
            arrivedNoSightTicks++;
            if (arrivedNoSightTicks >= 28) {
                skippedBlocks.put(currentWalkTarget, System.currentTimeMillis() + SKIP_WALK_DURATION_MS);
                currentWalkTarget = null;
                arrivedNoSightTicks = 0;
                walkScanTicks = 0;
                if (is3x3Center && routeIndex >= 0) {
                    routeIndex++;
                }
                return;
            }
        } else {
            arrivedNoSightTicks = 0;
        }

        if (++statusTickCounter >= 12) {
            statusTickCounter = 0;
            if (moveResult == MovementController.MoveResult.BLOCKED_HAZARD) {
                client.player.sendMessage(
                        Text.literal("[AutoMine] Layer Y=" + activeLayerY + " | Dung truoc vuc sau/lava"),
                        true
                );
            } else {
                String tag = is3x3Center ? ("vong #" + (ring + 1) + " 3x3") : "vien 1x1";
                client.player.sendMessage(
                        Text.literal("[AutoMine] Layer Y=" + activeLayerY + " | Di doc khung " + tag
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
        visualTargetPos = null;
        resetRoute();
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
