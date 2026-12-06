package com.automine.litematica;

import fi.dy.masa.litematica.world.WorldSchematic;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Top-down layer-by-layer scanner for Litematica schematics.
 * Guarantees 100% completion of activeLayerY before moving down to Y - 1,
 * preserves player footing while clearing horizontal 3x3 planes, and builds
 * pending layer boxes for orange outline rendering.
 */
public class SchematicScanner {

    public record MiningTarget(BlockPos pos, Direction hitSide, boolean use3x3, int score) {}

    public record PendingLayerBox(int minX, int maxX, int minZ, int maxZ, int y, boolean active) {}

    public record LayerScanResult(
            int activeLayerY,
            int activeLayerRemaining,
            int totalLayersRemaining,
            List<PendingLayerBox> pendingLayers
    ) {
        public static final LayerScanResult EMPTY =
                new LayerScanResult(Integer.MIN_VALUE, 0, 0, Collections.emptyList());
    }

    /**
     * Checks whether a block needs clearing, is breakable (hardness >= 0),
     * and is not adjacent to lava.
     */
    public static boolean isMineableBlock(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            BlockPos pos,
            SchematicBounds bounds,
            AutoMineConfig config
    ) {
        if (client.world == null || schematicWorld == null) {
            return false;
        }
        BlockState state = client.world.getBlockState(pos);
        if (state.isAir() || state.getHardness(client.world, pos) < 0.0f) {
            return false;
        }
        return Area3x3Calculator.needsClearing(client, schematicWorld, pos, bounds, config)
                && !Area3x3Calculator.isAdjacentToLava(client, pos);
    }

    /**
     * Performs a unified top-down scan across all loaded layers of the schematic,
     * finding the highest unfinished layer Y, exact block count on that layer,
     * and all pending orange layer boxes.
     */
    public static LayerScanResult scanLayers(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int maxLayerYOverride,
            Set<BlockPos> skippedPositions
    ) {
        if (client.player == null || client.world == null || schematicWorld == null) {
            return LayerScanResult.EMPTY;
        }

        List<PendingLayerBox> pendingLayers = new ArrayList<>();
        int activeLayerY = Integer.MIN_VALUE;
        int activeLayerRemaining = 0;
        int totalLayersRemaining = 0;

        List<SchematicBounds.IntBox> boxes = bounds.getBoxes();
        BlockPos.Mutable mutable = new BlockPos.Mutable();

        if (!boxes.isEmpty()) {
            int globalMaxY = Integer.MIN_VALUE;
            int globalMinY = Integer.MAX_VALUE;
            for (SchematicBounds.IntBox box : boxes) {
                if (box.maxY() > globalMaxY) globalMaxY = box.maxY();
                if (box.minY() < globalMinY) globalMinY = box.minY();
            }

            int startY = Math.min(globalMaxY, maxLayerYOverride);
            for (int y = startY; y >= globalMinY; y--) {
                int layerCount = 0;
                List<SchematicBounds.IntBox> boxesWithBlocks = null;

                for (SchematicBounds.IntBox box : boxes) {
                    if (y < box.minY() || y > box.maxY()) {
                        continue;
                    }
                    int boxCount = countMineableInBoxLayer(
                            client, schematicWorld, bounds, config, box, y, skippedPositions, mutable
                    );
                    if (boxCount > 0) {
                        layerCount += boxCount;
                        if (boxesWithBlocks == null) {
                            boxesWithBlocks = new ArrayList<>();
                        }
                        boxesWithBlocks.add(box);
                    }
                }

                if (layerCount > 0 && boxesWithBlocks != null) {
                    totalLayersRemaining++;
                    boolean isActive = (activeLayerY == Integer.MIN_VALUE);
                    if (isActive) {
                        activeLayerY = y;
                        activeLayerRemaining = layerCount;
                    }
                    for (SchematicBounds.IntBox box : boxesWithBlocks) {
                        pendingLayers.add(new PendingLayerBox(
                                box.minX(), box.maxX(), box.minZ(), box.maxZ(), y, isActive
                        ));
                    }
                }
            }

            return new LayerScanResult(activeLayerY, activeLayerRemaining, totalLayersRemaining, pendingLayers);
        }

        // Fallback when placement bounds are unavailable: scan cube around player top-down
        BlockPos origin = client.player.getBlockPos();
        int horizRadius = 16;
        int topY = Math.min(origin.getY() + 10, maxLayerYOverride);
        int bottomY = origin.getY() - 10;

        for (int y = topY; y >= bottomY; y--) {
            int count = 0;
            int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
            int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;

            for (int dx = -horizRadius; dx <= horizRadius; dx++) {
                for (int dz = -horizRadius; dz <= horizRadius; dz++) {
                    int bx = origin.getX() + dx;
                    int bz = origin.getZ() + dz;
                    mutable.set(bx, y, bz);
                    if (!skippedPositions.contains(mutable)
                            && isMineableBlock(client, schematicWorld, mutable, bounds, config)) {
                        count++;
                        if (bx < minX) minX = bx;
                        if (bx > maxX) maxX = bx;
                        if (bz < minZ) minZ = bz;
                        if (bz > maxZ) maxZ = bz;
                    }
                }
            }

            if (count > 0) {
                totalLayersRemaining++;
                boolean isActive = (activeLayerY == Integer.MIN_VALUE);
                if (isActive) {
                    activeLayerY = y;
                    activeLayerRemaining = count;
                }
                pendingLayers.add(new PendingLayerBox(minX, maxX, minZ, maxZ, y, isActive));
            }
        }

        return new LayerScanResult(activeLayerY, activeLayerRemaining, totalLayersRemaining, pendingLayers);
    }

    private static int countMineableInBoxLayer(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            SchematicBounds.IntBox box,
            int y,
            Set<BlockPos> skippedPositions,
            BlockPos.Mutable mutable
    ) {
        int count = 0;
        for (int x = box.minX(); x <= box.maxX(); x++) {
            int chunkX = x >> 4;
            for (int z = box.minZ(); z <= box.maxZ(); z++) {
                if (!client.world.getChunkManager().isChunkLoaded(chunkX, z >> 4)) {
                    continue;
                }
                mutable.set(x, y, z);
                if (!skippedPositions.contains(mutable)
                        && isMineableBlock(client, schematicWorld, mutable, bounds, config)) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * Finds the nearest remaining block strictly on activeLayerY (when layerByLayer is true)
     * so MovementController can walk the player into mining range.
     */
    public static BlockPos findNearestWalkTarget(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int activeLayerY,
            Set<BlockPos> skippedPositions
    ) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || schematicWorld == null) {
            return null;
        }
        if (config.layerByLayer && activeLayerY == Integer.MIN_VALUE) {
            return null;
        }

        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();

        BlockPos bestPos = null;
        double bestDistSq = Double.MAX_VALUE;
        BlockPos.Mutable mutable = new BlockPos.Mutable();

        List<SchematicBounds.IntBox> boxes = bounds.getBoxes();
        if (!boxes.isEmpty()) {
            for (SchematicBounds.IntBox box : boxes) {
                int minY = config.layerByLayer ? activeLayerY : box.minY();
                int maxY = config.layerByLayer ? activeLayerY : box.maxY();
                if (minY > box.maxY() || maxY < box.minY()) {
                    continue;
                }
                int clampedMinY = Math.max(minY, box.minY());
                int clampedMaxY = Math.min(maxY, box.maxY());

                for (int y = clampedMaxY; y >= clampedMinY; y--) {
                    for (int x = box.minX(); x <= box.maxX(); x++) {
                        int chunkX = x >> 4;
                        for (int z = box.minZ(); z <= box.maxZ(); z++) {
                            if (!client.world.getChunkManager().isChunkLoaded(chunkX, z >> 4)) {
                                continue;
                            }
                            double dx = (x + 0.5) - px;
                            double dy = (y + 0.5) - py;
                            double dz = (z + 0.5) - pz;
                            double distSq = config.layerByLayer ? (dx * dx + dz * dz) : (dx * dx + dy * dy + dz * dz);
                            if (distSq >= bestDistSq) {
                                continue;
                            }
                            mutable.set(x, y, z);
                            if (!skippedPositions.contains(mutable)
                                    && isMineableBlock(client, schematicWorld, mutable, bounds, config)) {
                                bestDistSq = distSq;
                                bestPos = mutable.toImmutable();
                            }
                        }
                    }
                }
            }
            return bestPos;
        }

        BlockPos origin = player.getBlockPos();
        int horizRadius = 20;
        int minY = config.layerByLayer ? activeLayerY : origin.getY() - 6;
        int maxY = config.layerByLayer ? activeLayerY : origin.getY() + 6;
        for (int y = maxY; y >= minY; y--) {
            for (int dx = -horizRadius; dx <= horizRadius; dx++) {
                for (int dz = -horizRadius; dz <= horizRadius; dz++) {
                    int bx = origin.getX() + dx;
                    int bz = origin.getZ() + dz;
                    double ddx = (bx + 0.5) - px;
                    double ddy = (y + 0.5) - py;
                    double ddz = (bz + 0.5) - pz;
                    double distSq = config.layerByLayer ? (ddx * ddx + ddz * ddz) : (ddx * ddx + ddy * ddy + ddz * ddz);
                    if (distSq >= bestDistSq) {
                        continue;
                    }
                    mutable.set(bx, y, bz);
                    if (!skippedPositions.contains(mutable)
                            && isMineableBlock(client, schematicWorld, mutable, bounds, config)) {
                        bestDistSq = distSq;
                        bestPos = mutable.toImmutable();
                    }
                }
            }
        }
        return bestPos;
    }

    /**
     * Selects the best reachable block to mine.
     * In layer-by-layer mode:
     *  - Strictly locked to y == activeLayerY (never touches Y - 1).
     *  - 3x3 swings are restricted to UP/DOWN faces so the 3x3 plane stays flat on activeLayerY.
     *  - Avoids breaking the block directly under the player's feet until surrounding blocks are cleared.
     */
    public static MiningTarget findBestTarget(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int activeLayerY,
            Set<BlockPos> skippedPositions
    ) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || schematicWorld == null) {
            return null;
        }
        if (config.layerByLayer && activeLayerY == Integer.MIN_VALUE) {
            return null;
        }

        Vec3d eyePos = player.getEyePos();
        BlockPos origin = player.getBlockPos();
        BlockPos footingPos = BlockPos.ofFloored(player.getX(), player.getY() - 0.1, player.getZ());
        int radius = (int) Math.ceil(config.maxReach) + 1;

        if (config.layerByLayer && Math.abs((activeLayerY + 0.5) - eyePos.y) > config.maxReach + 1.25) {
            return null;
        }

        boolean has3x3Pick = ToolManager.find3x3PickaxeSlot(player, config) != -1;
        boolean allow3x3 = has3x3Pick && config.mode != AutoMineConfig.MineMode.FORCE_1X1;
        boolean allow1x1 = config.mode != AutoMineConfig.MineMode.FORCE_3X3;
        int minScoreNeeded = (config.mode == AutoMineConfig.MineMode.FORCE_3X3) ? 1 : config.min3x3Score;

        MiningTarget best3x3 = null;
        boolean best3x3BreaksFooting = true;
        double best3x3HorizDistSq = Double.MAX_VALUE;

        MiningTarget best1x1 = null;
        boolean best1x1BreaksFooting = true;
        boolean best1x1TopFace = false;
        int best1x1Y = Integer.MIN_VALUE;
        double best1x1HorizDistSq = Double.MAX_VALUE;

        int minY = config.layerByLayer ? activeLayerY : origin.getY() - radius;
        int maxY = config.layerByLayer ? activeLayerY : origin.getY() + radius;
        double coarseReachSq = (config.maxReach + 0.85) * (config.maxReach + 0.85);

        for (int y = maxY; y >= minY; y--) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos candidate = new BlockPos(origin.getX() + dx, y, origin.getZ() + dz);
                    if (skippedPositions.contains(candidate)) {
                        continue;
                    }
                    if (eyePos.squaredDistanceTo(Vec3d.ofCenter(candidate)) > coarseReachSq) {
                        continue;
                    }
                    if (!isMineableBlock(client, schematicWorld, candidate, bounds, config)) {
                        continue;
                    }

                    double hdx = (candidate.getX() + 0.5) - player.getX();
                    double hdz = (candidate.getZ() + 0.5) - player.getZ();
                    double horizDistSq = hdx * hdx + hdz * hdz;

                    for (Direction face : Direction.values()) {
                        if (!RotationController.canSeeFace(client, candidate, face, config.maxReach)) {
                            continue;
                        }

                        boolean isVerticalFace = face.getAxis() == Direction.Axis.Y;
                        boolean faceSafeFor3x3 = !config.layerByLayer || isVerticalFace;

                        if (allow3x3 && faceSafeFor3x3) {
                            int score = Area3x3Calculator.evaluate3x3Center(
                                    client, schematicWorld, candidate, face, bounds, config
                            );
                            if (score >= minScoreNeeded) {
                                boolean breaksFooting = isVerticalFace
                                        && candidate.getY() == footingPos.getY()
                                        && Math.abs(candidate.getX() - footingPos.getX()) <= 1
                                        && Math.abs(candidate.getZ() - footingPos.getZ()) <= 1;

                                boolean isBetter = false;
                                if (best3x3 == null) {
                                    isBetter = true;
                                } else if (breaksFooting != best3x3BreaksFooting) {
                                    isBetter = !breaksFooting;
                                } else if (score != best3x3.score()) {
                                    isBetter = score > best3x3.score();
                                } else if (y != best3x3.pos().getY()) {
                                    isBetter = y > best3x3.pos().getY();
                                } else if (horizDistSq < best3x3HorizDistSq) {
                                    isBetter = true;
                                }

                                if (isBetter) {
                                    best3x3 = new MiningTarget(candidate, face, true, score);
                                    best3x3BreaksFooting = breaksFooting;
                                    best3x3HorizDistSq = horizDistSq;
                                }
                            }
                        }

                        if (allow1x1) {
                            boolean breaksFooting = candidate.equals(footingPos);
                            boolean isBetter = false;
                            if (best1x1 == null) {
                                isBetter = true;
                            } else if (breaksFooting != best1x1BreaksFooting) {
                                isBetter = !breaksFooting;
                            } else if (y != best1x1Y) {
                                isBetter = y > best1x1Y;
                            } else if (config.layerByLayer && isVerticalFace != best1x1TopFace) {
                                isBetter = isVerticalFace;
                            } else if (horizDistSq < best1x1HorizDistSq) {
                                isBetter = true;
                            }

                            if (isBetter) {
                                best1x1 = new MiningTarget(candidate, face, false, 1);
                                best1x1BreaksFooting = breaksFooting;
                                best1x1TopFace = isVerticalFace;
                                best1x1Y = y;
                                best1x1HorizDistSq = horizDistSq;
                            }
                        }
                    }
                }
            }
        }

        return best3x3 != null ? best3x3 : best1x1;
    }

    public static boolean isTargetStillValid(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            MiningTarget target,
            int activeLayerY,
            Set<BlockPos> skippedPositions
    ) {
        if (target == null || client.player == null || client.world == null) {
            return false;
        }
        if (skippedPositions.contains(target.pos())) {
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
        return isMineableBlock(client, schematicWorld, target.pos(), bounds, config);
    }
}
