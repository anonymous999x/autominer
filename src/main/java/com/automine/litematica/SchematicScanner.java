package com.automine.litematica;

import fi.dy.masa.litematica.world.WorldSchematic;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.fluid.Fluids;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Hard-locked Litematica scanner with front-only 3x3 wall/floor targeting
 * and safe dig-down column detection for top-down layer-by-layer mining.
 */
public class SchematicScanner {

    // Tight front cone (+/- 45 deg = 90 deg front view) so 3x3 only targets blocks ahead
    private static final double PICK_FRONT_CONE_DEG = 45.0;
    private static final double KEEP_FRONT_CONE_DEG = 65.0;

    public record MiningTarget(BlockPos pos, Direction hitSide, boolean use3x3, int score) {}

    public record PendingLayerBox(int minX, int maxX, int minZ, int maxZ, int y, boolean active) {}

    public record LayerScanResult(
            int activeLayerY,
            int activeBandBottomY,
            int activeLayerRemaining,
            int totalLayersRemaining,
            List<PendingLayerBox> pendingLayers
    ) {
        public static final LayerScanResult EMPTY =
                new LayerScanResult(Integer.MIN_VALUE, Integer.MIN_VALUE, 0, 0, Collections.emptyList());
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

    /**
     * Evaluates a 3x3 swing plane strictly inside Litematica bounds and (when layerByLayer is on)
     * strictly inside [bandBottomY .. bandTopY] so it never breaks the floor below the current layer.
     */
    public static int evaluate3x3Score(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            BlockPos center,
            Direction face,
            SchematicBounds bounds,
            AutoMineConfig config,
            int bandTopY,
            int bandBottomY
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

        boolean checkBand = config.layerByLayer && bandTopY != Integer.MIN_VALUE && bandBottomY != Integer.MIN_VALUE;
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
                if (checkBand && (p.getY() < bandBottomY || p.getY() > bandTopY)) {
                    return -1;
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

    /**
     * Scans all active Litematica boxes top-down.
     * When use3x3Bands is true, groups the highest unfinished blocks into a 3-block-tall
     * layer band [activeBandBottomY .. activeLayerY] so a 3x3 pickaxe can clear walls
     * straight ahead and then dig down into the next 3-block band.
     */
    public static LayerScanResult scanLayers(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int maxLayerYOverride,
            Set<BlockPos> skippedPositions,
            boolean use3x3Bands
    ) {
        if (client.player == null || client.world == null || bounds == null || !bounds.hasBounds()) {
            return LayerScanResult.EMPTY;
        }

        List<SchematicBounds.IntBox> boxes = bounds.getBoxes();
        List<PendingLayerBox> pendingLayers = new ArrayList<>();
        int activeLayerY = Integer.MIN_VALUE;
        int activeBandBottomY = Integer.MIN_VALUE;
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
                if (activeLayerY == Integer.MIN_VALUE) {
                    activeLayerY = y;
                    activeBandBottomY = use3x3Bands ? Math.max(globalMinY, y - 2) : y;
                }
                boolean inActiveBand = (y <= activeLayerY && y >= activeBandBottomY);
                if (inActiveBand) {
                    activeLayerRemaining += layerCount;
                }
                boolean highlight = (y == activeLayerY || y == activeBandBottomY);
                for (SchematicBounds.IntBox box : boxesWithBlocks) {
                    pendingLayers.add(new PendingLayerBox(
                            box.minX(), box.maxX(), box.minZ(), box.maxZ(), y, highlight
                    ));
                }
            }
        }

        return new LayerScanResult(
                activeLayerY, activeBandBottomY, activeLayerRemaining, totalLayersRemaining, pendingLayers
        );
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

    private static boolean isHazardBlock(MinecraftClient client, BlockPos pos) {
        BlockState state = client.world.getBlockState(pos);
        return state.getFluidState().isOf(Fluids.LAVA)
                || state.isOf(Blocks.LAVA)
                || state.isOf(Blocks.FIRE)
                || state.isOf(Blocks.SOUL_FIRE)
                || state.isOf(Blocks.MAGMA_BLOCK);
    }

    /**
     * Verifies that digging straight down at pos is safe:
     * mineable, inside Litematica bounds, no lava below/adjacent, and no > 3-block fall below.
     */
    public static boolean isSafeDigDownBlock(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            BlockPos pos,
            SchematicBounds bounds,
            AutoMineConfig config
    ) {
        if (client.world == null || pos == null) {
            return false;
        }
        if (!isMineableBlock(client, schematicWorld, pos, bounds, config)) {
            return false;
        }
        // Check lava/fire/magma directly underneath (1..3 blocks down)
        for (int d = 1; d <= 3; d++) {
            BlockPos below = pos.down(d);
            if (isHazardBlock(client, below) || Area3x3Calculator.isAdjacentToLava(client, below)) {
                return false;
            }
        }
        // Ensure there is solid ground within 3 blocks beneath pos (no sudden lethal cave drop)
        boolean hasSolidFloor = false;
        for (int d = 1; d <= 4; d++) {
            BlockPos below = pos.down(d);
            BlockState st = client.world.getBlockState(below);
            if (!st.isAir() && !st.getCollisionShape(client.world, below).isEmpty()) {
                hasSolidFloor = true;
                break;
            }
        }
        return hasSolidFloor;
    }

    /**
     * Finds the nearest safe block at digY inside the Litematica box to walk onto and dig straight down.
     * Prefers blocks at least 1 block inward from the box border so a 3x3 downward swing fits cleanly.
     */
    public static BlockPos findSafeDigDownColumn(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int digY,
            int bandTopY,
            int bandBottomY,
            Set<BlockPos> skippedPositions
    ) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || bounds == null || !bounds.hasBounds()) {
            return null;
        }

        double px = player.getX();
        double pz = player.getZ();

        BlockPos best3x3Spot = null;
        double best3x3DistSq = Double.MAX_VALUE;

        BlockPos bestAnySpot = null;
        double bestAnyDistSq = Double.MAX_VALUE;

        BlockPos.Mutable mutable = new BlockPos.Mutable();
        for (SchematicBounds.IntBox box : bounds.getBoxes()) {
            if (digY < box.minY() || digY > box.maxY()) {
                continue;
            }
            for (int x = box.minX(); x <= box.maxX(); x++) {
                int chunkX = x >> 4;
                for (int z = box.minZ(); z <= box.maxZ(); z++) {
                    if (!client.world.getChunkManager().isChunkLoaded(chunkX, z >> 4)) {
                        continue;
                    }
                    double dx = (x + 0.5) - px;
                    double dz = (z + 0.5) - pz;
                    double distSq = dx * dx + dz * dz;
                    if (distSq >= bestAnyDistSq && distSq >= best3x3DistSq) {
                        continue;
                    }

                    mutable.set(x, digY, z);
                    if (skippedPositions.contains(mutable)) {
                        continue;
                    }
                    // Headroom above digY must be passable so the player can actually stand there
                    BlockState above1 = client.world.getBlockState(mutable.up());
                    BlockState above2 = client.world.getBlockState(mutable.up(2));
                    if (!above1.getCollisionShape(client.world, mutable.up()).isEmpty()
                            || !above2.getCollisionShape(client.world, mutable.up(2)).isEmpty()) {
                        continue;
                    }

                    BlockPos imm = mutable.toImmutable();
                    if (!isSafeDigDownBlock(client, schematicWorld, imm, bounds, config)) {
                        continue;
                    }

                    if (distSq < bestAnyDistSq) {
                        bestAnyDistSq = distSq;
                        bestAnySpot = imm;
                    }

                    if (distSq < best3x3DistSq
                            && evaluate3x3Score(client, schematicWorld, imm, Direction.UP, bounds, config, bandTopY, bandBottomY) >= 1) {
                        best3x3DistSq = distSq;
                        best3x3Spot = imm;
                    }
                }
            }
        }

        return best3x3Spot != null ? best3x3Spot : bestAnySpot;
    }

    public static BlockPos findNearest3x3CenterWalkTarget(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int bandTopY,
            int bandBottomY,
            Set<BlockPos> skippedPositions
    ) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || bounds == null || !bounds.hasBounds()) {
            return null;
        }
        if (config.layerByLayer && bandTopY == Integer.MIN_VALUE) {
            return null;
        }

        List<SchematicBounds.IntBox> boxes = bounds.getBoxes();
        int minScoreNeeded = (config.mode == AutoMineConfig.MineMode.FORCE_3X3) ? 1 : config.min3x3Score;
        boolean full3Band = config.layerByLayer && (bandTopY - bandBottomY == 2);
        int preferredCenterY = full3Band ? (bandTopY - 1) : bandTopY;

        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();

        BlockPos bestAligned = null;
        double bestAlignedDistSq = Double.MAX_VALUE;

        BlockPos bestAny = null;
        double bestAnyDistSq = Double.MAX_VALUE;

        // Pass 1: Grid-aligned 3x3 centers inside the active band
        for (SchematicBounds.IntBox box : boxes) {
            int minY = config.layerByLayer ? bandBottomY : box.minY();
            int maxY = config.layerByLayer ? bandTopY : box.maxY();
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

            // Check preferred wall-center Y first when in a 3-block band
            int scanStartY = full3Band ? preferredCenterY : clampedMaxY;
            int scanEndY = full3Band ? preferredCenterY : clampedMinY;
            if (scanStartY > clampedMaxY) scanStartY = clampedMaxY;
            if (scanEndY < clampedMinY) scanEndY = clampedMinY;

            for (int y = scanStartY; y >= scanEndY; y--) {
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
                        if (hasValid3x3Plane(client, schematicWorld, pos, bounds, config, bandTopY, bandBottomY, minScoreNeeded)) {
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

        // Pass 2: Any remaining valid 3x3 center in the active band
        BlockPos.Mutable mutable = new BlockPos.Mutable();
        for (SchematicBounds.IntBox box : boxes) {
            int minY = config.layerByLayer ? bandBottomY : box.minY();
            int maxY = config.layerByLayer ? bandTopY : box.maxY();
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
                        if (hasValid3x3Plane(client, schematicWorld, imm, bounds, config, bandTopY, bandBottomY, minScoreNeeded)) {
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
            int bandTopY,
            int bandBottomY,
            int minScoreNeeded
    ) {
        Direction[] axes = {Direction.NORTH, Direction.EAST, Direction.UP};
        for (Direction face : axes) {
            if (isFaceAllowedFor3x3(center.getY(), face, config, bandTopY, bandBottomY)
                    && evaluate3x3Score(client, schematicWorld, center, face, bounds, config, bandTopY, bandBottomY) >= minScoreNeeded) {
                return true;
            }
        }
        return false;
    }

    private static boolean isFaceAllowedFor3x3(
            int candidateY,
            Direction face,
            AutoMineConfig config,
            int bandTopY,
            int bandBottomY
    ) {
        if (!config.layerByLayer) {
            return true;
        }
        if (face.getAxis() == Direction.Axis.Y) {
            return candidateY >= bandBottomY && candidateY <= bandTopY;
        }
        // Horizontal wall face (NORTH/SOUTH/EAST/WEST): allowed ONLY on exact center Y of a 3-block band
        return (bandTopY - bandBottomY == 2) && (candidateY == bandTopY - 1);
    }

    public static BlockPos findNearest1x1WalkTarget(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int bandTopY,
            int bandBottomY,
            Set<BlockPos> skippedPositions
    ) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || bounds == null || !bounds.hasBounds()) {
            return null;
        }
        if (config.layerByLayer && bandTopY == Integer.MIN_VALUE) {
            return null;
        }

        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();

        BlockPos bestPos = null;
        double bestDistSq = Double.MAX_VALUE;
        BlockPos.Mutable mutable = new BlockPos.Mutable();

        for (SchematicBounds.IntBox box : bounds.getBoxes()) {
            int minY = config.layerByLayer ? bandBottomY : box.minY();
            int maxY = config.layerByLayer ? bandTopY : box.maxY();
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
     * Selects the best directly visible block strictly IN FRONT of the player (+/- 45 deg cone).
     * Supports front vertical wall faces for 3x3 bands (so the player mines straight through walls ahead)
     * as well as horizontal UP/DOWN faces, while never targeting through walls or behind the player.
     */
    public static MiningTarget findBestTarget(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config,
            int bandTopY,
            int bandBottomY,
            Set<BlockPos> skippedPositions,
            boolean allow1x1Fallback
    ) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || bounds == null || !bounds.hasBounds()) {
            return null;
        }
        if (config.layerByLayer && bandTopY == Integer.MIN_VALUE) {
            return null;
        }

        List<SchematicBounds.IntBox> boxes = bounds.getBoxes();
        Vec3d eyePos = player.getEyePos();
        BlockPos origin = player.getBlockPos();
        BlockPos footingPos = BlockPos.ofFloored(player.getX(), player.getY() - 0.1, player.getZ());
        int radius = (int) Math.ceil(config.maxReach) + 1;

        boolean has3x3Pick = ToolManager.find3x3PickaxeSlot(player, config) != -1;
        boolean allow3x3 = has3x3Pick && config.mode != AutoMineConfig.MineMode.FORCE_1X1;
        boolean allow1x1 = allow1x1Fallback && config.mode != AutoMineConfig.MineMode.FORCE_3X3;
        int minScoreNeeded = (config.mode == AutoMineConfig.MineMode.FORCE_3X3) ? 1 : config.min3x3Score;

        MiningTarget best3x3 = null;
        boolean best3x3BreaksFooting = true;
        boolean best3x3Aligned = false;
        double best3x3FrontMetric = Double.MAX_VALUE;

        MiningTarget best1x1 = null;
        boolean best1x1BreaksFooting = true;
        int best1x1Y = Integer.MIN_VALUE;
        double best1x1DistSq = Double.MAX_VALUE;

        int minY = config.layerByLayer ? bandBottomY : origin.getY() - radius;
        int maxY = config.layerByLayer ? bandTopY : origin.getY() + radius;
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

                        // Strictly in front of player & directly visible (never through walls)
                        if (!RotationController.isInFrontOfPlayer(player, aimPoint, PICK_FRONT_CONE_DEG)) {
                            continue;
                        }
                        if (!RotationController.canSeeFace(client, candidate, face, config.maxReach)) {
                            continue;
                        }

                        double faceDistSq = eyePos.squaredDistanceTo(aimPoint);
                        double align = RotationController.getForwardAlignment(player, aimPoint);
                        // Lower metric = closer and more dead-center in front of the player
                        double frontMetric = faceDistSq + (1.0 - align) * 6.0;

                        if (allow3x3 && isFaceAllowedFor3x3(y, face, config, bandTopY, bandBottomY)) {
                            int score = evaluate3x3Score(
                                    client, schematicWorld, candidate, face, bounds, config, bandTopY, bandBottomY
                            );
                            if (score >= minScoreNeeded) {
                                boolean breaksFooting = face.getAxis() == Direction.Axis.Y
                                        && candidate.getY() == footingPos.getY()
                                        && Math.abs(candidate.getX() - footingPos.getX()) <= 1
                                        && Math.abs(candidate.getZ() - footingPos.getZ()) <= 1;
                                boolean aligned = isGridAligned3x3Center(candidate, face, boxes);

                                boolean isBetter = false;
                                if (best3x3 == null) {
                                    isBetter = true;
                                } else if (breaksFooting != best3x3BreaksFooting) {
                                    isBetter = !breaksFooting;
                                } else if (score != best3x3.score()) {
                                    isBetter = score > best3x3.score();
                                } else if (Math.abs(frontMetric - best3x3FrontMetric) > 1.2) {
                                    isBetter = frontMetric < best3x3FrontMetric;
                                } else if (aligned != best3x3Aligned) {
                                    isBetter = aligned;
                                } else if (frontMetric < best3x3FrontMetric) {
                                    isBetter = true;
                                }

                                if (isBetter) {
                                    best3x3 = new MiningTarget(candidate, face, true, score);
                                    best3x3BreaksFooting = breaksFooting;
                                    best3x3Aligned = aligned;
                                    best3x3FrontMetric = frontMetric;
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
                            } else if (faceDistSq < best1x1DistSq) {
                                isBetter = true;
                            }

                            if (isBetter) {
                                best1x1 = new MiningTarget(candidate, face, false, 1);
                                best1x1BreaksFooting = breaksFooting;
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
            int bandTopY,
            int bandBottomY,
            Set<BlockPos> skippedPositions
    ) {
        if (target == null || client.player == null || client.world == null || bounds == null || !bounds.hasBounds()) {
            return false;
        }
        if (!bounds.contains(target.pos()) || skippedPositions.contains(target.pos())) {
            return false;
        }
        if (config.layerByLayer) {
            if (bandTopY == Integer.MIN_VALUE
                    || target.pos().getY() > bandTopY
                    || target.pos().getY() < bandBottomY) {
                return false;
            }
            if (target.use3x3() && !isFaceAllowedFor3x3(target.pos().getY(), target.hitSide(), config, bandTopY, bandBottomY)) {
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
            int score = evaluate3x3Score(
                    client, schematicWorld, target.pos(), target.hitSide(), bounds, config, bandTopY, bandBottomY
            );
            int minNeeded = (config.mode == AutoMineConfig.MineMode.FORCE_3X3) ? 1 : config.min3x3Score;
            return score >= minNeeded;
        }
        return isMineableBlock(client, schematicWorld, target.pos(), bounds, config);
    }
}
