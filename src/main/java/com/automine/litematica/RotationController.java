package com.automine.litematica;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/**
 * Handles strict front-cone filtering, dual-raycast line-of-sight verification
 * (never targets through walls), and smooth vanilla-safe camera aiming.
 */
public class RotationController {

    public static Vec3d getFaceAimPoint(BlockPos pos, Direction face) {
        return new Vec3d(
                pos.getX() + 0.5 + face.getOffsetX() * 0.5,
                pos.getY() + 0.5 + face.getOffsetY() * 0.5,
                pos.getZ() + 0.5 + face.getOffsetZ() * 0.5
        );
    }

    /**
     * Checks that a target point lies strictly in front of the player's horizontal facing
     * direction within +/- maxHorizAngleDeg (never behind or far off to the side).
     */
    public static boolean isInFrontOfPlayer(
            ClientPlayerEntity player,
            Vec3d point,
            double maxHorizAngleDeg
    ) {
        if (player == null || point == null) {
            return false;
        }

        Vec3d eyePos = player.getEyePos();
        double dx = point.x - eyePos.x;
        double dy = point.y - eyePos.y;
        double dz = point.z - eyePos.z;
        double dist3dSq = dx * dx + dy * dy + dz * dz;
        if (dist3dSq < 1e-6) {
            return true;
        }

        double yawRad = Math.toRadians(player.getYaw());
        double lookHorizX = -Math.sin(yawRad);
        double lookHorizZ = Math.cos(yawRad);

        double horizDistSq = dx * dx + dz * dz;
        if (horizDistSq < 0.25) {
            // Directly below/above player: only accept if player is actually looking toward it
            double pitchRad = Math.toRadians(player.getPitch());
            double cosPitch = Math.cos(pitchRad);
            double look3dX = lookHorizX * cosPitch;
            double look3dY = -Math.sin(pitchRad);
            double look3dZ = lookHorizZ * cosPitch;
            double dot3d = (dx * look3dX + dy * look3dY + dz * look3dZ) / Math.sqrt(dist3dSq);
            return dot3d >= 0.45;
        }

        double invHoriz = 1.0 / Math.sqrt(horizDistSq);
        double horizDot = (dx * lookHorizX + dz * lookHorizZ) * invHoriz;
        double minCos = Math.cos(Math.toRadians(maxHorizAngleDeg));
        return horizDot >= minCos;
    }

    /**
     * Returns angular closeness to the player's horizontal facing direction (1.0 = dead center ahead).
     */
    public static double getForwardAlignment(ClientPlayerEntity player, Vec3d point) {
        if (player == null || point == null) {
            return -1.0;
        }
        Vec3d eyePos = player.getEyePos();
        double dx = point.x - eyePos.x;
        double dz = point.z - eyePos.z;
        double horizDistSq = dx * dx + dz * dz;
        if (horizDistSq < 1e-6) {
            return 1.0;
        }
        double yawRad = Math.toRadians(player.getYaw());
        double lookHorizX = -Math.sin(yawRad);
        double lookHorizZ = Math.cos(yawRad);
        return (dx * lookHorizX + dz * lookHorizZ) / Math.sqrt(horizDistSq);
    }

    /**
     * Strict line-of-sight check to the center of the given block face.
     * Guarantees the block is never targeted through solid walls, glass, slabs, or buried faces.
     */
    public static boolean canSeeFace(
            MinecraftClient client,
            BlockPos pos,
            Direction face,
            double maxReach
    ) {
        if (client == null || client.player == null || client.world == null || pos == null || face == null) {
            return false;
        }

        Vec3d eyePos = client.player.getEyePos();
        Vec3d faceCenter = getFaceAimPoint(pos, face);

        // 1. Player's eye must be strictly on the outer/front side of this face
        double sideDot = (eyePos.x - faceCenter.x) * face.getOffsetX()
                + (eyePos.y - faceCenter.y) * face.getOffsetY()
                + (eyePos.z - faceCenter.z) * face.getOffsetZ();
        if (sideDot <= 0.01) {
            return false;
        }

        Vec3d toFace = faceCenter.subtract(eyePos);
        double distSq = toFace.lengthSquared();
        if (distSq < 1e-6 || distSq > maxReach * maxReach) {
            return false;
        }

        double dist = Math.sqrt(distSq);
        Vec3d dir = toFace.multiply(1.0 / dist);
        Vec3d rayEnd = eyePos.add(dir.multiply(maxReach + 0.05));

        // 2. OUTLINE raycast (matches vanilla crosshair): must hit this exact block & face first
        BlockHitResult outlineHit = client.world.raycast(new RaycastContext(
                eyePos,
                rayEnd,
                RaycastContext.ShapeType.OUTLINE,
                RaycastContext.FluidHandling.NONE,
                client.player
        ));
        if (outlineHit.getType() != HitResult.Type.BLOCK
                || !outlineHit.getBlockPos().equals(pos)
                || outlineHit.getSide() != face) {
            return false;
        }

        double hitDistSq = outlineHit.getPos().squaredDistanceTo(eyePos);
        if (hitDistSq > maxReach * maxReach) {
            return false;
        }

        // 3. COLLIDER raycast: reject if any solid collider sits closer than the target face
        BlockHitResult colliderHit = client.world.raycast(new RaycastContext(
                eyePos,
                rayEnd,
                RaycastContext.ShapeType.COLLIDER,
                RaycastContext.FluidHandling.NONE,
                client.player
        ));
        if (colliderHit.getType() == HitResult.Type.BLOCK
                && !colliderHit.getBlockPos().equals(pos)
                && colliderHit.getPos().squaredDistanceTo(eyePos) < hitDistSq - 1e-4) {
            return false;
        }

        return true;
    }

    /**
     * Smoothly rotates the player camera toward aimPoint, returning true once within tolerance.
     */
    public static boolean rotateSmoothlyTowards(
            MinecraftClient client,
            ClientPlayerEntity player,
            Vec3d aimPoint,
            AutoMineConfig config
    ) {
        if (player == null || aimPoint == null || config == null) {
            return false;
        }

        Vec3d eyePos = player.getEyePos();
        double dx = aimPoint.x - eyePos.x;
        double dy = aimPoint.y - eyePos.y;
        double dz = aimPoint.z - eyePos.z;
        double horizDist = Math.sqrt(dx * dx + dz * dz);

        float targetYaw = horizDist < 1e-4
                ? player.getYaw()
                : (float) Math.toDegrees(Math.atan2(-dx, dz));
        float rawPitch = (float) (-Math.toDegrees(Math.atan2(dy, horizDist)));
        float targetPitch = MathHelper.clamp(rawPitch, -90.0f, 90.0f);

        float currentYaw = player.getYaw();
        float currentPitch = player.getPitch();

        float deltaYaw = MathHelper.wrapDegrees(targetYaw - currentYaw);
        float deltaPitch = targetPitch - currentPitch;

        float maxStep = Math.max(1.0f, config.maxRotationStepDeg);
        float stepYaw = MathHelper.clamp(deltaYaw, -maxStep, maxStep);
        float stepPitch = MathHelper.clamp(deltaPitch, -maxStep, maxStep);

        player.setYaw(currentYaw + stepYaw);
        player.setPitch(MathHelper.clamp(currentPitch + stepPitch, -90.0f, 90.0f));

        float remainingYaw = Math.abs(MathHelper.wrapDegrees(targetYaw - player.getYaw()));
        float remainingPitch = Math.abs(targetPitch - player.getPitch());
        return remainingYaw <= config.aimToleranceDeg && remainingPitch <= config.aimToleranceDeg;
    }

    /**
     * Smoothly levels camera pitch back to a target angle (e.g. 0 deg after digging down).
     */
    public static boolean rotatePitchSmoothlyTo(
            ClientPlayerEntity player,
            float targetPitch,
            AutoMineConfig config
    ) {
        if (player == null || config == null) {
            return true;
        }
        float clampedTarget = MathHelper.clamp(targetPitch, -90.0f, 90.0f);
        float currentPitch = player.getPitch();
        float delta = clampedTarget - currentPitch;
        float maxStep = Math.max(1.0f, config.maxRotationStepDeg);
        float step = MathHelper.clamp(delta, -maxStep, maxStep);
        player.setPitch(MathHelper.clamp(currentPitch + step, -90.0f, 90.0f));
        return Math.abs(clampedTarget - player.getPitch()) <= config.aimToleranceDeg;
    }
}
