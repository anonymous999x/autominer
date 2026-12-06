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
 * Hard-locked Litematica region scanner.
 * Mines ONLY visible blocks in front of the player (never through walls or behind the back)
 * for both 3x3 and 1x1 modes while staying strictly inside active Litematica bounding boxes.
 */
public class SchematicScanner {

    // Horizontal forward cone: +/- 60 deg (120 deg front view) to pick targets, +/- 75 deg to keep breaking
    private static final double PICK_FRONT_CONE_DEG = 60.0;
    private static final double KEEP_FRONT_CONE_DEG = 75.0;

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

    public static boolean is3x3PlaneInsideBounds(
            BlockPos center,
            Direction face,
            List<SchematicBounds.IntBox> boxes
    ) {
        if (boxes == null || boxes.isEmpty()) {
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
        if (client.world == null || bounds == null || !bounds.hasBounds()) {
            return false;
        }
        if (!bounds.contains(pos)) {
            return false;
        }
        BlockState state = client.world.getBlockState(pos);
        if (state.isAir()
                || !state.getFluidState().isEmpty()
                || state.getHardness(client.world, pos) < 0.0f) {
            return false;
        }
        if (Area3x3Calculator.isAdjacentToLava(client, pos)) {
            return false;
        }
        if (bounds.getSourceType() == SchematicBounds.SourceType.PLACEMENT && schematicWorld != null) {
            return Area3x3Calculator.needsClearing(client, schematicWorld, pos, bounds, config);
        }
        return true;
    }

    public static int evaluate3x3Score(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            BlockPos center,
            Direction face,
            SchematicBounds bounds,
            AutoMineConfig config
    ) {
        if (client.world == null || bounds == null || !bounds.hasBounds()) {
            return -1;
        }
        if (!isMineableBlock(client, schematicWorld, center, bounds, config)) {
            return -1;
        }
        if (!is3x3PlaneInsideBounds(center, face, bounds.getBoxes())) {
            return -1;
        }

        boolean checkSchematic = (bounds.getSourceType() == SchematicBounds.SourceType.PLACEMENT && schematicWorld != null);
        int cx = center.getX();
        int cy = center.getY();
        int cz = center.getZ();
        int score = 0;
        BlockPos.Mutable p = new BlockPos.Mutable();

        for (int a = -1; a <= 1; a++) {
            for (int b = -1; b <= 1; b++) {
                switch (face.getAxis()) {
                    case Y -> p.set(cx + a, cy, cz + b);
                    case Z -> p.set(cx + a, cy + b, cz);
                    case X -> p.set(cx, cy + a, cz + b);
                }
                if (!bounds.contains(p)) {
                    return -1;
                }
                if (Area3x3Calculator.isAdjacentToLava(client, p)) {
                    return -1;
                }
                BlockState state = client.world.getBlockState(p);
                if (state.isAir() || !state.getFluidState().isEmpty() || state.getHardness(client.world, p) < 0.0f) {
                    continue;
                }
                if (checkSchematic && !Area3x3Calculator.needsClearing(client, schematicWorld, p, bounds, config)) {
                    return -1;
                }
                score++;
            }
        }
        return score;
    }

    public static LayerScanResult scanLayers(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int maxLayerYOverride,
            Set<BlockPos> skippedPositions
    ) {
        if (client.player == null || client.world == null || bounds == null || !bounds.hasBounds()) {
            return LayerScanResult.EMPTY;
        }

        List<SchematicBounds.IntBox> boxes = bounds.getBoxes();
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

    public static BlockPos findNearest3x3CenterWalkTarget(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int activeLayerY,
            Set<BlockPos> skippedPositions
    ) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || bounds == null || !bounds.hasBounds()) {
            return null;
        }
        if (config.layerByLayer && activeLayerY == Integer.MIN_VALUE) {
            return null;
        }

        List<SchematicBounds.IntBox> boxes = bounds.getBoxes();
        int minScoreNeeded = (config.mode == AutoMineConfig.MineMode.FORCE_3X3) ? 1 : config.min3x3Score;
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();

        BlockPos bestAligned = null;
        double bestAlignedDistSq = Double.MAX_VALUE;

        BlockPos bestAny = null;
        double bestAnyDistSq = Double.MAX_VALUE;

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
        if (config.layerByLayer) {
            return evaluate3x3Score(client, schematicWorld, center, Direction.UP, bounds, config) >= minScoreNeeded;
        }
        Direction[] axes = {Direction.UP, Direction.NORTH, Direction.EAST};
        for (Direction face : axes) {
            if (evaluate3x3Score(client, schematicWorld, center, face, bounds, config) >= minScoreNeeded) {
                return true;
            }
        }
        return false;
    }

    public static BlockPos findNearest1x1WalkTarget(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int activeLayerY,
            Set<BlockPos> skippedPositions
    ) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || bounds == null || !bounds.hasBounds()) {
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

        for (SchematicBounds.IntBox box : bounds.getBoxes()) {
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

    /**
     * Selects the best directly visible block in front of the player (both 3x3 and 1x1).
     * Never selects blocks behind the player or occluded behind walls.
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
        if (player == null || client.world == null || bounds == null || !bounds.hasBounds()) {
            return null;
        }
        if (config.layerByLayer && activeLayerY == Integer.MIN_VALUE) {
            return null;
        }

        List<SchematicBounds.IntBox> boxes = bounds.getBoxes();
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
        double best3x3DistSq = Double.MAX_VALUE;

        MiningTarget best1x1 = null;
        boolean best1x1BreaksFooting = true;
        boolean best1x1TopFace = false;
        int best1x1Y = Integer.MIN_VALUE;
        double best1x1DistSq = Double.MAX_VALUE;

        int minY = config.layerByLayer ? activeLayerY : origin.getY() - radius;
        int maxY = config.layerByLayer ? activeLayerY : origin.getY() + radius;
        double coarseReachSq = (config.maxReach + 0.85) * (config.maxReach + 0.85);

        for (int y = maxY; y >= minY; y--) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos candidate = new BlockPos(origin.getX() + dx, y, origin.getZ() + dz);
                    if (!bounds.contains(candidate) || skippedPositions.contains(candidate)) {
                        continue;
                    }
                    double centerDistSq = eyePos.squaredDistanceTo(Vec3d.ofCenter(candidate));
                    if (centerDistSq > coarseReachSq) {
                        continue;
                    }
                    if (!isMineableBlock(client, schematicWorld, candidate, bounds, config)) {
                        continue;
                    }

                    for (Direction face : Direction.values()) {
                        Vec3d aimPoint = RotationController.getFaceAimPoint(candidate, face);

                        // Strictly require target face to be in front of player AND directly visible (no walls)
                        if (!RotationController.isInFrontOfPlayer(player, aimPoint, PICK_FRONT_CONE_DEG)) {
                            continue;
                        }
                        if (!RotationController.canSeeFace(client, candidate, face, config.maxReach)) {
                            continue;
                        }

                        double faceDistSq = eyePos.squaredDistanceTo(aimPoint);
                        boolean isVerticalFace = face.getAxis() == Direction.Axis.Y;
                        boolean faceSafeFor3x3 = !config.layerByLayer || isVerticalFace;

                        if (allow3x3 && faceSafeFor3x3) {
                            int score = evaluate3x3Score(client, schematicWorld, candidate, face, bounds, config);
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
                                } else if (faceDistSq < best3x3DistSq) {
                                    isBetter = true;
                                }

                                if (isBetter) {
                                    best3x3 = new MiningTarget(candidate, face, true, score);
                                    best3x3BreaksFooting = breaksFooting;
                                    best3x3Aligned = aligned;
                                    best3x3DistSq = faceDistSq;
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
                            } else if (faceDistSq < best1x1DistSq) {
                                isBetter = true;
                            }

                            if (isBetter) {
                                best1x1 = new MiningTarget(candidate, face, false, 1);
                                best1x1BreaksFooting = breaksFooting;
                                best1x1TopFace = isVerticalFace;
                                best1x1Y = y;
                                best1x1DistSq = faceDistSq;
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
        if (target == null || client.player == null || client.world == null || bounds == null || !bounds.hasBounds()) {
            return false;
        }
        if (!bounds.contains(target.pos()) || skippedPositions.contains(target.pos())) {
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
        Vec3d aimPoint = RotationController.getFaceAimPoint(target.pos(), target.hitSide());
        if (!RotationController.isInFrontOfPlayer(client.player, aimPoint, KEEP_FRONT_CONE_DEG)) {
            return false;
        }
        if (!RotationController.canSeeFace(client, target.pos(), target.hitSide(), config.maxReach)) {
            return false;
        }
        if (target.use3x3()) {
            int score = evaluate3x3Score(client, schematicWorld, target.pos(), target.hitSide(), bounds, config);
            int minNeeded = (config.mode == AutoMineConfig.MineMode.FORCE_3X3) ? 1 : config.min3x3Score;
            return score >= minNeeded;
        }
        return isMineableBlock(client, schematicWorld, target.pos(), bounds, config);
    }
}
