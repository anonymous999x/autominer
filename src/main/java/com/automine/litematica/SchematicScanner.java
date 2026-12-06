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
 * Schematic-frame-locked scanner for Litematica AutoMiner.
 * - Strictly respects active Litematica placement bounding boxes when strictBounds is enabled.
 * - Ensures every 3x3 swing stays 100% inside the schematic frame.
 * - Prioritizes grid-aligned 3x3 centers (step 3 inward from schematic frame edges)
 *   and provides dedicated walk targets to 3x3 centers before any 1x1 cleanup.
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

    public static boolean isPosInAnyBox(int x, int y, int z, List<SchematicBounds.IntBox> boxes) {
        for (SchematicBounds.IntBox box : boxes) {
            if (x >= box.minX() && x <= box.maxX()
                    && y >= box.minY() && y <= box.maxY()
                    && z >= box.minZ() && z <= box.maxZ()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Verifies that all 9 blocks of the 3x3 swing plane lie strictly inside
     * the active Litematica schematic bounding boxes.
     */
    public static boolean is3x3PlaneInsideBounds(
            BlockPos center,
            Direction face,
            List<SchematicBounds.IntBox> boxes,
            boolean strictBounds
    ) {
        if (!strictBounds) {
            return true;
        }
        if (boxes.isEmpty()) {
            return false;
        }
        int cx = center.getX();
        int cy = center.getY();
        int cz = center.getZ();

        switch (face.getAxis()) {
            case Y -> {
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (!isPosInAnyBox(cx + dx, cy, cz + dz, boxes)) {
                            return false;
                        }
                    }
                }
            }
            case Z -> {
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        if (!isPosInAnyBox(cx + dx, cy + dy, cz, boxes)) {
                            return false;
                        }
                    }
                }
            }
            case X -> {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (!isPosInAnyBox(cx, cy + dy, cz + dz, boxes)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    /**
     * Checks whether a coordinate falls on an optimal 3x3 grid center inside [min..max]:
     * min+1, min+4, min+7, ... plus max-1 for clean full-width coverage inside the frame.
     */
    private static boolean isGridAxisCenter(int coord, int min, int max) {
        if (max - min < 2) {
            return false;
        }
        if (coord < min + 1 || coord > max - 1) {
            return false;
        }
        return ((coord - (min + 1)) % 3 == 0) || (coord == max - 1);
    }

    private static boolean isGridAligned3x3Center(
            BlockPos center,
            Direction face,
            List<SchematicBounds.IntBox> boxes
    ) {
        int cx = center.getX();
        int cy = center.getY();
        int cz = center.getZ();

        for (SchematicBounds.IntBox box : boxes) {
            if (cx < box.minX() || cx > box.maxX()
                    || cy < box.minY() || cy > box.maxY()
                    || cz < box.minZ() || cz > box.maxZ()) {
                continue;
            }
            return switch (face.getAxis()) {
                case Y -> isGridAxisCenter(cx, box.minX(), box.maxX())
                        && isGridAxisCenter(cz, box.minZ(), box.maxZ());
                case Z -> isGridAxisCenter(cx, box.minX(), box.maxX())
                        && isGridAxisCenter(cy, box.minY(), box.maxY());
                case X -> isGridAxisCenter(cz, box.minZ(), box.maxZ())
                        && isGridAxisCenter(cy, box.minY(), box.maxY());
            };
        }
        return false;
    }

    private static List<Integer> buildAxisGridCenters(int min, int max) {
        List<Integer> centers = new ArrayList<>();
        if (max - min < 2) {
            return centers;
        }
        int last = Integer.MIN_VALUE;
        for (int c = min + 1; c <= max - 1; c += 3) {
            centers.add(c);
            last = c;
        }
        if (last != max - 1) {
            centers.add(max - 1);
        }
        return centers;
    }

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
        if (config.strictBounds && !isPosInAnyBox(pos.getX(), pos.getY(), pos.getZ(), bounds.getBoxes())) {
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
     * Scans all active Litematica schematic boxes top-down.
     * When strictBounds is enabled and no schematic placement frame is active, returns EMPTY.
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

        List<SchematicBounds.IntBox> boxes = bounds.getBoxes();
        if (boxes.isEmpty()) {
            if (config.strictBounds) {
                return LayerScanResult.EMPTY;
            }
            return scanFallbackAroundPlayer(client, schematicWorld, bounds, config, maxLayerYOverride, skippedPositions);
        }

        List<PendingLayerBox> pendingLayers = new ArrayList<>();
        int activeLayerY = Integer.MIN_VALUE;
        int activeLayerRemaining = 0;
        int totalLayersRemaining = 0;
        BlockPos.Mutable mutable = new BlockPos.Mutable();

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

    private static LayerScanResult scanFallbackAroundPlayer(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int maxLayerYOverride,
            Set<BlockPos> skippedPositions
    ) {
        List<PendingLayerBox> pendingLayers = new ArrayList<>();
        int activeLayerY = Integer.MIN_VALUE;
        int activeLayerRemaining = 0;
        int totalLayersRemaining = 0;

        BlockPos origin = client.player.getBlockPos();
        BlockPos.Mutable mutable = new BlockPos.Mutable();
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
     * Finds the nearest valid 3x3 center strictly inside the Litematica schematic frame
     * so the bot auto-walks straight to 3x3 centers instead of falling back to 1x1.
     * Pass 1 checks exact 3x3 grid-aligned centers; Pass 2 checks any remaining 3x3 center.
     */
    public static BlockPos findNearest3x3CenterWalkTarget(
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

        List<SchematicBounds.IntBox> boxes = bounds.getBoxes();
        if (boxes.isEmpty()) {
            return null;
        }

        int minScoreNeeded = (config.mode == AutoMineConfig.MineMode.FORCE_3X3) ? 1 : config.min3x3Score;
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();

        BlockPos bestAligned = null;
        double bestAlignedDistSq = Double.MAX_VALUE;

        BlockPos bestAny = null;
        double bestAnyDistSq = Double.MAX_VALUE;

        // Pass 1: Fast scan of exact 3x3 grid-aligned centers inside each schematic box
        for (SchematicBounds.IntBox box : boxes) {
            int minY = config.layerByLayer ? activeLayerY : box.minY();
            int maxY = config.layerByLayer ? activeLayerY : box.maxY();
            if (minY > box.maxY() || maxY < box.minY()) {
                continue;
            }
            int clampedMinY = Math.max(minY, box.minY());
            int clampedMaxY = Math.min(maxY, box.maxY());

            List<Integer> xCenters = buildAxisGridCenters(box.minX(), box.maxX());
            List<Integer> zCenters = buildAxisGridCenters(box.minZ(), box.maxZ());
            if (xCenters.isEmpty() || zCenters.isEmpty()) {
                continue;
            }

            for (int y = clampedMaxY; y >= clampedMinY; y--) {
                for (int cx : xCenters) {
                    int chunkX = cx >> 4;
                    for (int cz : zCenters) {
                        if (!client.world.getChunkManager().isChunkLoaded(chunkX, cz >> 4)) {
                            continue;
                        }
                        double dx = (cx + 0.5) - px;
                        double dy = (y + 0.5) - py;
                        double dz = (cz + 0.5) - pz;
                        double distSq = config.layerByLayer ? (dx * dx + dz * dz) : (dx * dx + dy * dy + dz * dz);
                        if (distSq >= bestAlignedDistSq) {
                            continue;
                        }

                        BlockPos pos = new BlockPos(cx, y, cz);
                        if (skippedPositions.contains(pos)
                                || !isMineableBlock(client, schematicWorld, pos, bounds, config)) {
                            continue;
                        }
                        if (hasValid3x3Plane(client, schematicWorld, pos, bounds, config, minScoreNeeded)) {
                            bestAlignedDistSq = distSq;
                            bestAligned = pos;
                        }
                    }
                }
            }
        }

        if (bestAligned != null) {
            return bestAligned;
        }

        // Pass 2: Any non-grid 3x3 center strictly inside the schematic frame
        BlockPos.Mutable mutable = new BlockPos.Mutable();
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
                        if (distSq >= bestAnyDistSq) {
                            continue;
                        }

                        mutable.set(x, y, z);
                        if (skippedPositions.contains(mutable)
                                || !isMineableBlock(client, schematicWorld, mutable, bounds, config)) {
                            continue;
                        }
                        BlockPos imm = mutable.toImmutable();
                        if (hasValid3x3Plane(client, schematicWorld, imm, bounds, config, minScoreNeeded)) {
                            bestAnyDistSq = distSq;
                            bestAny = imm;
                        }
                    }
                }
            }
        }

        return bestAny;
    }

    private static boolean hasValid3x3Plane(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            BlockPos center,
            SchematicBounds bounds,
            AutoMineConfig config,
            int minScoreNeeded
    ) {
        List<SchematicBounds.IntBox> boxes = bounds.getBoxes();
        if (config.layerByLayer) {
            return is3x3PlaneInsideBounds(center, Direction.UP, boxes, config.strictBounds)
                    && Area3x3Calculator.evaluate3x3Center(
                            client, schematicWorld, center, Direction.UP, bounds, config
                    ) >= minScoreNeeded;
        }
        Direction[] axes = {Direction.UP, Direction.NORTH, Direction.EAST};
        for (Direction face : axes) {
            if (is3x3PlaneInsideBounds(center, face, boxes, config.strictBounds)
                    && Area3x3Calculator.evaluate3x3Center(
                            client, schematicWorld, center, face, bounds, config
                    ) >= minScoreNeeded) {
                return true;
            }
        }
        return false;
    }

    /**
     * Finds the nearest remaining 1x1 block strictly inside the schematic frame
     * (used only after all 3x3 centers on the active layer are finished).
     */
    public static BlockPos findNearest1x1WalkTarget(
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

        List<SchematicBounds.IntBox> boxes = bounds.getBoxes();
        if (boxes.isEmpty() && config.strictBounds) {
            return null;
        }

        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();

        BlockPos bestPos = null;
        double bestDistSq = Double.MAX_VALUE;
        BlockPos.Mutable mutable = new BlockPos.Mutable();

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
     * Selects the best reachable block inside the Litematica schematic frame.
     * When allow1x1Fallback is false, ONLY returns valid 3x3 centers (grid-aligned first).
     */
    public static MiningTarget findBestTarget(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int activeLayerY,
            Set<BlockPos> skippedPositions,
            boolean allow1x1Fallback
    ) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || schematicWorld == null) {
            return null;
        }
        List<SchematicBounds.IntBox> boxes = bounds.getBoxes();
        if (config.strictBounds && boxes.isEmpty()) {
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
        boolean allow1x1 = allow1x1Fallback && config.mode != AutoMineConfig.MineMode.FORCE_3X3;
        int minScoreNeeded = (config.mode == AutoMineConfig.MineMode.FORCE_3X3) ? 1 : config.min3x3Score;

        MiningTarget best3x3 = null;
        boolean best3x3BreaksFooting = true;
        boolean best3x3Aligned = false;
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

                        if (allow3x3
                                && faceSafeFor3x3
                                && is3x3PlaneInsideBounds(candidate, face, boxes, config.strictBounds)) {
                            int score = Area3x3Calculator.evaluate3x3Center(
                                    client, schematicWorld, candidate, face, bounds, config
                            );
                            if (score >= minScoreNeeded) {
                                boolean breaksFooting = isVerticalFace
                                        && candidate.getY() == footingPos.getY()
                                        && Math.abs(candidate.getX() - footingPos.getX()) <= 1
                                        && Math.abs(candidate.getZ() - footingPos.getZ()) <= 1;
                                boolean aligned = isGridAligned3x3Center(candidate, face, boxes);

                                boolean isBetter = false;
                                if (best3x3 == null) {
                                    isBetter = true;
                                } else if (breaksFooting != best3x3BreaksFooting) {
                                    isBetter = !breaksFooting;
                                } else if (aligned != best3x3Aligned) {
                                    isBetter = aligned;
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
                                    best3x3Aligned = aligned;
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
        if (config.strictBounds && !bounds.hasBounds()) {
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
            if (!is3x3PlaneInsideBounds(target.pos(), target.hitSide(), bounds.getBoxes(), config.strictBounds)) {
                return false;
            }
            int score = Area3x3Calculator.evaluate3x3Center(
                    client, schematicWorld, target.pos(), target.hitSide(), bounds, config
            );
            int minNeeded = (config.mode == AutoMineConfig.MineMode.FORCE_3X3) ? 1 : config.min3x3Score;
            return score >= minNeeded;
        }
        return isMineableBlock(client, schematicWorld, target.pos(), bounds, config);
    }
}
