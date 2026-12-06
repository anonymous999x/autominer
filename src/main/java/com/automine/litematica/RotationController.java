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
 * Handles strict line-of-sight verification (never targets through walls),
 * front-of-player cone filtering, and smooth vanilla-safe camera aiming.
 */
public class RotationController {

    /**
     * Exact center point on the target face of a block.
     */
    public static Vec3d getFaceAimPoint(BlockPos pos, Direction face) {
        return new Vec3d(
                pos.getX() + 0.5 + face.getOffsetX() * 0.5,
                pos.getY() + 0.5 + face.getOffsetY() * 0.5,
                pos.getZ() + 0.5 + face.getOffsetZ() * 0.5
        );
    }

    /**
     * Checks that a target point lies strictly in front of the player's current facing direction
     * (within maxHorizAngleDeg left/right horizontally and inside the forward 3D view hemisphere).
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
        double pitchRad = Math.toRadians(player.getPitch());
        double lookHorizX = -Math.sin(yawRad);
        double lookHorizZ = Math.cos(yawRad);
        double cosPitch = Math.cos(pitchRad);
        double look3dX = lookHorizX * cosPitch;
        double look3dY = -Math.sin(pitchRad);
        double look3dZ = lookHorizZ * cosPitch;

        // Reject anything behind the player's 3D view
        double invDist3d = 1.0 / Math.sqrt(dist3dSq);
        double dot3d = (dx * look3dX + dy * look3dY + dz * look3dZ) * invDist3d;
        if (dot3d < 0.15) {
            return false;
        }

        // If directly above/below feet horizontally, require actively looking toward it
        double horizDistSq = dx * dx + dz * dz;
        if (horizDistSq < 0.25) {
            return dot3d >= 0.55;
        }

        double invHoriz = 1.0 / Math.sqrt(horizDistSq);
        double horizDot = (dx * lookHorizX + dz * lookHorizZ) * invHoriz;
        double minCos = Math.cos(Math.toRadians(maxHorizAngleDeg));
        return horizDot >= minCos;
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

        // 3. COLLIDER raycast: reject if any solid wall collider sits closer than the target face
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

        float targetYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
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
}
