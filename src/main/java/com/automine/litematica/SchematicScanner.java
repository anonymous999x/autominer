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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Hard-locked Litematica scanner for 1-block-deep horizontal 3x3 clearing.
 * Builds concentric square-ring 3x3 center routes straight along the Litematica frame
 * (outer perimeter inward, 3 blocks per step) and always targets the UP face (1 block down)
 * until the entire layer is cleared before stepping down 1 block to Y - 1.
 */
public class SchematicScanner {

    private static final double MANUAL_FRONT_CONE_DEG = 55.0;

    public record MiningTarget(BlockPos pos, Direction hitSide, boolean use3x3, int score) {}

    public record PendingLayerBox(int minX, int maxX, int minZ, int maxZ, int y, boolean active) {}

    public record RoutePoint(BlockPos pos, int ring) {}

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
     * Verifies all 9 horizontal blocks of the 3x3 plane at (center.x +/- 1, center.y, center.z +/- 1)
     * lie strictly inside the active Litematica frame.
     */
    public static boolean isHorizontal3x3InsideBounds(
            BlockPos center,
            List<SchematicBounds.IntBox> boxes
    ) {
        if (boxes == null || boxes.isEmpty() || center == null) {
            return false;
        }
        int cx = center.getX();
        int cy = center.getY();
        int cz = center.getZ();

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (!isPosInAnyBox(cx + dx, cy, cz + dz, boxes)) {
                    return false;
                }
            }
        }
        return true;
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

    /**
     * Evaluates a 1-block-deep horizontal 3x3 swing (hitting Direction.UP) strictly inside
     * the active Litematica frame at center.getY().
     * Returns -1 if any of the 9 blocks lies outside bounds, touches lava, or matches the schematic.
     */
    public static int evaluateHorizontal3x3Score(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            BlockPos center,
            SchematicBounds bounds,
            AutoMineConfig config
    ) {
        if (client.world == null || bounds == null || !bounds.hasBounds()) {
            return -1;
        }
        if (!isMineableBlock(client, schematicWorld, center, bounds, config)) {
            return -1;
        }
        if (!isHorizontal3x3InsideBounds(center, bounds.getBoxes())) {
            return -1;
        }

        boolean checkSchematic = (bounds.getSourceType() == SchematicBounds.SourceType.PLACEMENT && schematicWorld != null);
        int cx = center.getX();
        int cy = center.getY();
        int cz = center.getZ();
        int score = 0;
        BlockPos.Mutable p = new BlockPos.Mutable();

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                p.set(cx + dx, cy, cz + dz);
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

    /**
     * Generates an ordered list of 3x3 centers tracing concentric square rings straight along
     * all 4 sides of each Litematica box on layer Y (outer border inward, 3 blocks per step).
     */
    public static List<RoutePoint> buildSquare3x3Route(List<SchematicBounds.IntBox> boxes, int y) {
        if (boxes == null || boxes.isEmpty()) {
            return Collections.emptyList();
        }

        List<RoutePoint> route = new ArrayList<>();
        Set<BlockPos> seen = new LinkedHashSet<>();

        for (SchematicBounds.IntBox box : boxes) {
            if (y < box.minY() || y > box.maxY()) {
                continue;
            }
            if (box.maxX() - box.minX() < 2 || box.maxZ() - box.minZ() < 2) {
                continue;
            }

            int minCX = box.minX() + 1;
            int maxCX = box.maxX() - 1;
            int minCZ = box.minZ() + 1;
            int maxCZ = box.maxZ() - 1;

            int uMinX = box.minX();
            int uMaxX = box.maxX();
            int uMinZ = box.minZ();
            int uMaxZ = box.maxZ();
            int ring = 0;

            while (uMinX <= uMaxX && uMinZ <= uMaxZ) {
                int[] xRing = computeRingBounds(uMinX, uMaxX, minCX, maxCX);
                int[] zRing = computeRingBounds(uMinZ, uMaxZ, minCZ, maxCZ);

                int leftX = xRing[0];
                int rightX = xRing[1];
                int topZ = zRing[0];
                int bottomZ = zRing[1];

                // Side 1: North edge (West -> East)
                for (int x : buildSegmentCenters(leftX, rightX, minCX, maxCX)) {
                    addRoutePoint(route, seen, new BlockPos(x, y, topZ), ring);
                }
                // Side 2: East edge (North -> South)
                for (int z : buildSegmentCenters(topZ, bottomZ, minCZ, maxCZ)) {
                    addRoutePoint(route, seen, new BlockPos(rightX, y, z), ring);
                }
                // Side 3: South edge (East -> West)
                for (int x : buildSegmentCenters(rightX, leftX, minCX, maxCX)) {
                    addRoutePoint(route, seen, new BlockPos(x, y, bottomZ), ring);
                }
                // Side 4: West edge (South -> North)
                for (int z : buildSegmentCenters(bottomZ, topZ, minCZ, maxCZ)) {
                    addRoutePoint(route, seen, new BlockPos(leftX, y, z), ring);
                }

                if (uMaxX - uMinX + 1 <= 4) {
                    uMinX = uMaxX + 1;
                } else {
                    uMinX += 3;
                    uMaxX -= 3;
                }

                if (uMaxZ - uMinZ + 1 <= 4) {
                    uMinZ = uMaxZ + 1;
                } else {
                    uMinZ += 3;
                    uMaxZ -= 3;
                }

                ring++;
            }
        }

        return route;
    }

    private static void addRoutePoint(
            List<RoutePoint> route,
            Set<BlockPos> seen,
            BlockPos pos,
            int ring
    ) {
        if (seen.add(pos)) {
            route.add(new RoutePoint(pos, ring));
        }
    }

    private static int[] computeRingBounds(int uMin, int uMax, int minC, int maxC) {
        int len = uMax - uMin + 1;
        if (len <= 3) {
            int center = clampInt((uMin + uMax) / 2, minC, maxC);
            return new int[]{center, center};
        }
        if (len == 4) {
            int left = clampInt(uMin + 1, minC, maxC);
            int right = clampInt(uMax, minC, maxC);
            return new int[]{left, right};
        }
        int left = clampInt(uMin + 1, minC, maxC);
        int right = clampInt(uMax - 1, minC, maxC);
        return new int[]{left, right};
    }

    /**
     * Steps cleanly by 3 from start to end along one straight side of the square ring,
     * adjusting the penultimate center by 1 if needed so the corner center remains solid.
     */
    private static List<Integer> buildSegmentCenters(int start, int end, int minC, int maxC) {
        List<Integer> pts = new ArrayList<>();
        if (start == end) {
            pts.add(start);
            return pts;
        }
        int dir = start < end ? 1 : -1;
        int dist = Math.abs(end - start);
        for (int offset = 0; offset < dist; offset += 3) {
            pts.add(start + dir * offset);
        }
        int last = pts.get(pts.size() - 1);
        int gap = Math.abs(end - last);
        if (gap == 1 && pts.size() >= 2) {
            int adjusted = last - dir;
            if (adjusted >= minC && adjusted <= maxC) {
                pts.set(pts.size() - 1, adjusted);
            }
        }
        pts.add(end);
        return pts;
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * Scans all active Litematica boxes strictly 1 layer (1 block thick) at a time from top to bottom.
     * In FORCE_3X3 mode, a layer is considered finished once no valid 3x3 centers remain on that layer.
     */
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

        boolean force3x3Only = config.mode == AutoMineConfig.MineMode.FORCE_3X3;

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
                int boxCount = force3x3Only
                        ? countValid3x3InBoxLayer(client, schematicWorld, bounds, config, box, y, skippedPositions)
                        : countMineableInBoxLayer(client, schematicWorld, bounds, config, box, y, skippedPositions, mutable);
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

    private static int countValid3x3InBoxLayer(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            SchematicBounds.IntBox box,
            int y,
            Set<BlockPos> skippedPositions
    ) {
        List<RoutePoint> route = buildSquare3x3Route(Collections.singletonList(box), y);
        int count = 0;
        for (RoutePoint rp : route) {
            BlockPos pos = rp.pos();
            if (!client.world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) {
                continue;
            }
            if (skippedPositions.contains(pos)) {
                continue;
            }
            if (evaluateHorizontal3x3Score(client, schematicWorld, pos, bounds, config) >= 1) {
                count++;
            }
        }
        return count;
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
     * Picks the nearest valid starting waypoint on the outermost unfinished square ring.
     */
    public static int findStartingRouteIndex(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            List<RoutePoint> route,
            Set<BlockPos> skippedPositions,
            int minScoreNeeded
    ) {
        if (client.player == null || client.world == null || route == null || route.isEmpty()) {
            return -1;
        }

        int lowestRing = Integer.MAX_VALUE;
        for (RoutePoint rp : route) {
            if (rp.ring() > lowestRing) {
                break;
            }
            BlockPos pos = rp.pos();
            if (!client.world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) {
                continue;
            }
            if (skippedPositions.contains(pos)) {
                continue;
            }
            if (evaluateHorizontal3x3Score(client, schematicWorld, pos, bounds, config) >= minScoreNeeded) {
                lowestRing = rp.ring();
                break;
            }
        }

        if (lowestRing == Integer.MAX_VALUE) {
            return -1;
        }

        double px = client.player.getX();
        double pz = client.player.getZ();
        int bestIdx = -1;
        double bestDistSq = Double.MAX_VALUE;

        for (int i = 0; i < route.size(); i++) {
            RoutePoint rp = route.get(i);
            if (rp.ring() != lowestRing) {
                continue;
            }
            BlockPos pos = rp.pos();
            if (!client.world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) {
                continue;
            }
            if (skippedPositions.contains(pos)) {
                continue;
            }
            if (evaluateHorizontal3x3Score(client, schematicWorld, pos, bounds, config) < minScoreNeeded) {
                continue;
            }
            double dx = (pos.getX() + 0.5) - px;
            double dz = (pos.getZ() + 0.5) - pz;
            double distSq = dx * dx + dz * dz;
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                bestIdx = i;
            }
        }

        return bestIdx;
    }

    /**
     * Advances sequentially along the current square ring from currentIndex, wrapping within
     * that ring before moving inward to the next ring.
     */
    public static int findNextRouteIndex(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            List<RoutePoint> route,
            int currentIndex,
            Set<BlockPos> skippedPositions,
            int minScoreNeeded
    ) {
        if (client.world == null || route == null || route.isEmpty()) {
            return -1;
        }

        int size = route.size();
        int start = Math.max(0, Math.min(currentIndex, size - 1));
        int currentRing = route.get(start).ring();

        // 1. Finish remaining points on the current square ring in exact straight-line order
        int ringStart = start;
        while (ringStart > 0 && route.get(ringStart - 1).ring() == currentRing) {
            ringStart--;
        }
        int ringEnd = start;
        while (ringEnd + 1 < size && route.get(ringEnd + 1).ring() == currentRing) {
            ringEnd++;
        }
        int ringLen = ringEnd - ringStart + 1;
        for (int offset = 0; offset < ringLen; offset++) {
            int idx = ringStart + ((start - ringStart + offset) % ringLen);
            BlockPos pos = route.get(idx).pos();
            if (!client.world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) {
                continue;
            }
            if (skippedPositions.contains(pos)) {
                continue;
            }
            if (evaluateHorizontal3x3Score(client, schematicWorld, pos, bounds, config) >= minScoreNeeded) {
                return idx;
            }
        }

        // 2. Current ring finished -> jump to nearest valid point on the next inner ring
        return findStartingRouteIndex(client, schematicWorld, bounds, config, route, skippedPositions, minScoreNeeded);
    }

    /**
     * Manual-walk fallback: picks the closest directly visible 1-block-deep UP-face 3x3 center
     * in front of the player on activeLayerY (never through walls).
     */
    public static MiningTarget findBestFrontHorizontal3x3(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int activeLayerY,
            Set<BlockPos> skippedPositions,
            int minScoreNeeded
    ) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || bounds == null || !bounds.hasBounds()) {
            return null;
        }
        if (activeLayerY == Integer.MIN_VALUE) {
            return null;
        }

        Vec3d eyePos = player.getEyePos();
        BlockPos origin = player.getBlockPos();
        int radius = (int) Math.ceil(config.maxReach) + 1;
        double coarseReachSq = (config.maxReach + 0.85) * (config.maxReach + 0.85);

        MiningTarget best = null;
        double bestDistSq = Double.MAX_VALUE;

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                BlockPos candidate = new BlockPos(origin.getX() + dx, activeLayerY, origin.getZ() + dz);
                if (!bounds.contains(candidate) || skippedPositions.contains(candidate)) {
                    continue;
                }
                if (eyePos.squaredDistanceTo(Vec3d.ofCenter(candidate)) > coarseReachSq) {
                    continue;
                }
                Vec3d aimPoint = RotationController.getFaceAimPoint(candidate, Direction.UP);
                if (!RotationController.isInFrontOfPlayer(player, aimPoint, MANUAL_FRONT_CONE_DEG)) {
                    continue;
                }
                if (!RotationController.canSeeFace(client, candidate, Direction.UP, config.maxReach)) {
                    continue;
                }
                int score = evaluateHorizontal3x3Score(client, schematicWorld, candidate, bounds, config);
                if (score < minScoreNeeded) {
                    continue;
                }
                double distSq = eyePos.squaredDistanceTo(aimPoint);
                if (best == null || score > best.score() || (score == best.score() && distSq < bestDistSq)) {
                    best = new MiningTarget(candidate, Direction.UP, true, score);
                    bestDistSq = distSq;
                }
            }
        }
        return best;
    }

    /**
     * Finds the nearest remaining 1x1 block on activeLayerY strictly inside Litematica bounds.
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
     * Picks the best directly visible 1x1 block on activeLayerY (never through walls).
     */
    public static MiningTarget findBest1x1Target(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int activeLayerY,
            Set<BlockPos> skippedPositions,
            boolean requireFrontCone
    ) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || bounds == null || !bounds.hasBounds()) {
            return null;
        }
        if (config.layerByLayer && activeLayerY == Integer.MIN_VALUE) {
            return null;
        }

        Vec3d eyePos = player.getEyePos();
        BlockPos origin = player.getBlockPos();
        int radius = (int) Math.ceil(config.maxReach) + 1;
        double coarseReachSq = (config.maxReach + 0.85) * (config.maxReach + 0.85);

        int minY = config.layerByLayer ? activeLayerY : origin.getY() - radius;
        int maxY = config.layerByLayer ? activeLayerY : origin.getY() + radius;

        MiningTarget best = null;
        boolean bestTopFace = false;
        int bestY = Integer.MIN_VALUE;
        double bestDistSq = Double.MAX_VALUE;

        for (int y = maxY; y >= minY; y--) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos candidate = new BlockPos(origin.getX() + dx, y, origin.getZ() + dz);
                    if (!bounds.contains(candidate) || skippedPositions.contains(candidate)) {
                        continue;
                    }
                    if (eyePos.squaredDistanceTo(Vec3d.ofCenter(candidate)) > coarseReachSq) {
                        continue;
                    }
                    if (!isMineableBlock(client, schematicWorld, candidate, bounds, config)) {
                        continue;
                    }

                    for (Direction face : Direction.values()) {
                        Vec3d aimPoint = RotationController.getFaceAimPoint(candidate, face);
                        if (requireFrontCone
                                && !RotationController.isInFrontOfPlayer(player, aimPoint, MANUAL_FRONT_CONE_DEG)) {
                            continue;
                        }
                        if (!RotationController.canSeeFace(client, candidate, face, config.maxReach)) {
                            continue;
                        }
                        boolean isTop = (face == Direction.UP);
                        double distSq = eyePos.squaredDistanceTo(aimPoint);
                        if (best == null
                                || y > bestY
                                || (y == bestY && isTop != bestTopFace && isTop)
                                || (y == bestY && isTop == bestTopFace && distSq < bestDistSq)) {
                            best = new MiningTarget(candidate, face, false, 1);
                            bestTopFace = isTop;
                            bestY = y;
                            bestDistSq = distSq;
                        }
                    }
                }
            }
        }

        return best;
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
        if (config.layerByLayer && (activeLayerY == Integer.MIN_VALUE || target.pos().getY() != activeLayerY)) {
            return false;
        }
        if (target.use3x3() && target.hitSide() != Direction.UP) {
            return false;
        }
        if (!RotationController.canSeeFace(client, target.pos(), target.hitSide(), config.maxReach)) {
            return false;
        }
        if (target.use3x3()) {
            int minNeeded = (config.mode == AutoMineConfig.MineMode.FORCE_3X3) ? 1 : config.min3x3Score;
            return evaluateHorizontal3x3Score(client, schematicWorld, target.pos(), bounds, config) >= minNeeded;
        }
        return isMineableBlock(client, schematicWorld, target.pos(), bounds, config);
    }
}
