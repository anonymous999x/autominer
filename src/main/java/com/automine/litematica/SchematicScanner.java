package com.automine.litematica;

import fi.dy.masa.litematica.world.WorldSchematic;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/**
 * Scans blocks within reach against the Litematica schematic and selects either:
 * 1. The highest-scoring safe 3x3 CENTER block + face orientation (maximizing blocks cleared per swing), or
 * 2. A 1x1 edge cleanup block (top-down, closest first) when 3x3 would overmine the schematic.
 */
public class SchematicScanner {

    public record MiningTarget(BlockPos pos, Direction hitSide, boolean use3x3, int score) {}

    public static MiningTarget findBestTarget(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            SchematicBounds bounds,
            AutoMineConfig config
    ) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null) {
            return null;
        }

        Vec3d eyePos = player.getEyePos();
        BlockPos origin = player.getBlockPos();
        int radius = (int) Math.ceil(config.maxReach);

        boolean has3x3Pick = ToolManager.find3x3PickaxeSlot(player, config) != -1;
        boolean allow3x3 = has3x3Pick && config.mode != AutoMineConfig.MineMode.FORCE_1X1;
        boolean allow1x1 = config.mode != AutoMineConfig.MineMode.FORCE_3X3;

        MiningTarget best3x3 = null;
        double best3x3DistSq = Double.MAX_VALUE;

        MiningTarget best1x1 = null;
        int best1x1Y = Integer.MIN_VALUE;
        double best1x1DistSq = Double.MAX_VALUE;

        int minScoreNeeded = (config.mode == AutoMineConfig.MineMode.FORCE_3X3) ? 1 : config.min3x3Score;

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos candidate = origin.add(dx, dy, dz);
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

                        // 1. Evaluate as a 3x3 center block for this face plane
                        if (allow3x3) {
                            int score = Area3x3Calculator.evaluate3x3Center(
                                    client, schematicWorld, candidate, face, bounds, config
                            );
                            if (score >= minScoreNeeded) {
                                boolean isBetter = best3x3 == null
                                        || score > best3x3.score()
                                        || (score == best3x3.score() && candidate.getY() > best3x3.pos().getY())
                                        || (score == best3x3.score()
                                            && candidate.getY() == best3x3.pos().getY()
                                            && distSq < best3x3DistSq);

                                if (isBetter) {
                                    best3x3 = new MiningTarget(candidate.toImmutable(), face, true, score);
                                    best3x3DistSq = distSq;
                                }
                            }
                        }

                        // 2. Track best 1x1 edge fallback (top-down, closest first)
                        if (allow1x1) {
                            int y = candidate.getY();
                            if (best1x1 == null || y > best1x1Y || (y == best1x1Y && distSq < best1x1DistSq)) {
                                best1x1 = new MiningTarget(candidate.toImmutable(), face, false, 1);
                                best1x1Y = y;
                                best1x1DistSq = distSq;
                            }
                        }
                    }
                }
            }
        }

        // Always prefer safe 3x3 center targets over 1x1 edge trimming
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
            MiningTarget target
    ) {
        if (target == null || client.player == null || client.world == null) {
            return false;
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
