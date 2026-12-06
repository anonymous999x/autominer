package com.automine.litematica;

import fi.dy.masa.litematica.world.WorldSchematic;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.util.List;

/**
 * Scans blocks against the Litematica schematic strictly layer-by-layer (top-down)
 * when enabled, restricting 3x3 swings to horizontal (UP/DOWN) planes so lower layers
 * are never broken prematurely.
 */
public class SchematicScanner {

    public record MiningTarget(BlockPos pos, Direction hitSide, boolean use3x3, int score) {}

    /**
     * Scans active schematic bounding boxes from highest Y down to lowest Y and returns
     * the highest Y layer that still contains at least one safe, clearable block.
     * Returns Integer.MIN_VALUE when all loaded layers are cleared.
     */
    public static int findHighestActiveLayerY(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config
    ) {
        if (client.player == null || client.world == null) {
            return Integer.MIN_VALUE;
        }

        List<SchematicBounds.IntBox> boxes = bounds.getBoxes();
        BlockPos.Mutable mutable = new BlockPos.Mutable();

        if (!boxes.isEmpty()) {
            int globalMaxY = Integer.MIN_VALUE;
            int globalMinY = Integer.MAX_VALUE;
            for (SchematicBounds.IntBox box : boxes) {
                if (box.maxY() > globalMaxY) globalMaxY = box.maxY();
                if (box.minY() < globalMinY) globalMinY = box.minY();
            }

            for (int y = globalMaxY; y >= globalMinY; y--) {
                for (SchematicBounds.IntBox box : boxes) {
                    if (y < box.minY() || y > box.maxY()) {
                        continue;
                    }
                    for (int x = box.minX(); x <= box.maxX(); x++) {
                        int chunkX = x >> 4;
                        for (int z = box.minZ(); z <= box.maxZ(); z++) {
                            if (!client.world.getChunkManager().isChunkLoaded(chunkX, z >> 4)) {
                                continue;
                            }
                            mutable.set(x, y, z);
                            if (Area3x3Calculator.needsClearing(client, schematicWorld, mutable, bounds, config)
                                    && !Area3x3Calculator.isAdjacentToLava(client, mutable)) {
                                return y;
                            }
                        }
                    }
                }
            }
            return Integer.MIN_VALUE;
        }

        // Fallback if placement bounds are unavailable: scan nearby area top-down
        BlockPos origin = client.player.getBlockPos();
        int horizRadius = 12;
        int vertRadius = (int) Math.ceil(config.maxReach) + 4;

        for (int y = origin.getY() + vertRadius; y >= origin.getY() - vertRadius; y--) {
            for (int dx = -horizRadius; dx <= horizRadius; dx++) {
                for (int dz = -horizRadius; dz <= horizRadius; dz++) {
                    mutable.set(origin.getX() + dx, y, origin.getZ() + dz);
                    if (Area3x3Calculator.needsClearing(client, schematicWorld, mutable, bounds, config)
                            && !Area3x3Calculator.isAdjacentToLava(client, mutable)) {
                        return y;
                    }
                }
            }
        }

        return Integer.MIN_VALUE;
    }

    public static MiningTarget findBestTarget(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int activeLayerY
    ) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null) {
            return null;
        }

        if (config.layerByLayer && activeLayerY == Integer.MIN_VALUE) {
            return null;
        }

        Vec3d eyePos = player.getEyePos();
        BlockPos origin = player.getBlockPos();
        int radius = (int) Math.ceil(config.maxReach);

        if (config.layerByLayer && Math.abs(activeLayerY + 0.5 - eyePos.y) > config.maxReach + 1.0) {
            return null;
        }

        boolean has3x3Pick = ToolManager.find3x3PickaxeSlot(player, config) != -1;
        boolean allow3x3 = has3x3Pick && config.mode != AutoMineConfig.MineMode.FORCE_1X1;
        boolean allow1x1 = config.mode != AutoMineConfig.MineMode.FORCE_3X3;

        MiningTarget best3x3 = null;
        double best3x3DistSq = Double.MAX_VALUE;

        MiningTarget best1x1 = null;
        int best1x1Y = Integer.MIN_VALUE;
        double best1x1DistSq = Double.MAX_VALUE;

        int minScoreNeeded = (config.mode == AutoMineConfig.MineMode.FORCE_3X3) ? 1 : config.min3x3Score;

        int minY = config.layerByLayer ? activeLayerY : origin.getY() - radius;
        int maxY = config.layerByLayer ? activeLayerY : origin.getY() + radius;

        for (int y = maxY; y >= minY; y--) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos candidate = new BlockPos(origin.getX() + dx, y, origin.getZ() + dz);
                    double distSq = eyePos.squaredDistanceTo(Vec3d.ofCenter(candidate));
                    if (distSq > config.maxReach * config.maxReach) {
                        continue;
                    }

                    if (!Area3x3Calculator.needsClearing(client, schematicWorld, candidate, bounds, config)) {
                        continue;
                    }
                    if (Area3x3Calculator.isAdjacentToLava(client, candidate)) {
                        continue;
                    }

                    for (Direction face : Direction.values()) {
                        if (!RotationController.canSeeFace(client, candidate, face, config.maxReach)) {
                            continue;
                        }

                        // In layer-by-layer mode, 3x3 is ONLY allowed on UP/DOWN faces (horizontal X-Z plane)
                        // so the 3x3 swing never breaks into the layer below.
                        boolean faceSafeFor3x3 = !config.layerByLayer || face.getAxis() == Direction.Axis.Y;

                        if (allow3x3 && faceSafeFor3x3) {
                            int score = Area3x3Calculator.evaluate3x3Center(
                                    client, schematicWorld, candidate, face, bounds, config
                            );
                            if (score >= minScoreNeeded) {
                                boolean isBetter = best3x3 == null
                                        || score > best3x3.score()
                                        || (score == best3x3.score() && y > best3x3.pos().getY())
                                        || (score == best3x3.score()
                                            && y == best3x3.pos().getY()
                                            && distSq < best3x3DistSq);

                                if (isBetter) {
                                    best3x3 = new MiningTarget(candidate, face, true, score);
                                    best3x3DistSq = distSq;
                                }
                            }
                        }

                        // 1x1 edge fallback can hit any visible face safely on activeLayerY
                        if (allow1x1) {
                            if (best1x1 == null || y > best1x1Y || (y == best1x1Y && distSq < best1x1DistSq)) {
                                best1x1 = new MiningTarget(candidate, face, false, 1);
                                best1x1Y = y;
                                best1x1DistSq = distSq;
                            }
                        }
                    }
                }
            }
        }

        if (best3x3 != null) {
            return best3x3;
        }
        return best1x1;
    }

    public static boolean isTargetStillValid(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            MiningTarget target,
            int activeLayerY
    ) {
        if (target == null || client.player == null || client.world == null) {
            return false;
        }
        if (config.layerByLayer) {
            if (activeLayerY == Integer.MIN_VALUE || target.pos().getY() != activeLayerY) {
                return false;
            }
            if (target.use3x3() && target.hitSide().getAxis() != Direction.Axis.Y) {
                return false;
            }
        }
        if (!RotationController.canSeeFace(client, target.pos(), target.hitSide(), config.maxReach)) {
            return false;
        }
        if (target.use3x3()) {
            int score = Area3x3Calculator.evaluate3x3Center(
                    client, schematicWorld, target.pos(), target.hitSide(), bounds, config
            );
            int minNeeded = (config.mode == AutoMineConfig.MineMode.FORCE_3X3) ? 1 : config.min3x3Score;
            return score >= minNeeded;
        }
        return Area3x3Calculator.needsClearing(client, schematicWorld, target.pos(), bounds, config)
                && !Area3x3Calculator.isAdjacentToLava(client, target.pos());
    }
}
