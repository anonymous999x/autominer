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
 * Handles smooth vanilla-like camera rotation with mouse-sensitivity GCD quantization
 * and exact block-face raycasting so 3x3 planes align with the intended Direction.
 */
public class RotationController {

    /**
     * Returns an aim point directly on the specified face of the target block.
     */
    public static Vec3d getFaceAimPoint(BlockPos pos, Direction face) {
        return Vec3d.ofCenter(pos).add(
                face.getOffsetX() * 0.45,
                face.getOffsetY() * 0.45,
                face.getOffsetZ() * 0.45
        );
    }

    /**
     * Verifies line of sight from player eyes to the exact specified face of pos.
     */
    public static boolean canSeeFace(MinecraftClient client, BlockPos pos, Direction face, double maxReach) {
        if (client.player == null || client.world == null) {
            return false;
        }

        Vec3d start = client.player.getEyePos();
        Vec3d aimPoint = getFaceAimPoint(pos, face);
        if (start.squaredDistanceTo(aimPoint) > maxReach * maxReach) {
            return false;
        }

        // Only test faces oriented toward the player's eyes
        Vec3d toEyes = start.subtract(aimPoint);
        double dot = toEyes.x * face.getOffsetX()
                + toEyes.y * face.getOffsetY()
                + toEyes.z * face.getOffsetZ();
        if (dot <= 0.0) {
            return false;
        }

        BlockHitResult hit = client.world.raycast(new RaycastContext(
                start,
                aimPoint,
                RaycastContext.ShapeType.OUTLINE,
                RaycastContext.FluidHandling.NONE,
                client.player
        ));

        return hit.getType() == HitResult.Type.BLOCK
                && hit.getBlockPos().equals(pos)
                && hit.getSide() == face;
    }

    /**
     * Smoothly rotates the player's camera toward the target face point using
     * mouse-sensitivity GCD quantization.
     *
     * @return true once aimed within tolerance.
     */
    public static boolean rotateSmoothlyTowards(
            MinecraftClient client,
            ClientPlayerEntity player,
            Vec3d targetPoint,
            AutoMineConfig config
    ) {
        Vec3d eyes = player.getEyePos();
        double diffX = targetPoint.x - eyes.x;
        double diffY = targetPoint.y - eyes.y;
        double diffZ = targetPoint.z - eyes.z;
        double horizDist = Math.sqrt(diffX * diffX + diffZ * diffZ);

        float targetYaw = (float) (Math.toDegrees(Math.atan2(diffZ, diffX)) - 90.0);
        float targetPitch = (float) (-Math.toDegrees(Math.atan2(diffY, horizDist)));

        float yawDelta = MathHelper.wrapDegrees(targetYaw - player.getYaw());
        float pitchDelta = MathHelper.clamp(targetPitch, -90.0f, 90.0f) - player.getPitch();

        float yawStep = MathHelper.clamp(yawDelta, -config.maxRotationStepDeg, config.maxRotationStepDeg);
        float pitchStep = MathHelper.clamp(pitchDelta, -config.maxRotationStepDeg, config.maxRotationStepDeg);

        // Apply vanilla mouse sensitivity GCD quantization
        double sens = client.options.getMouseSensitivity().getValue();
        double f = sens * 0.6 + 0.2;
        double gcd = f * f * f * 1.2;
        if (gcd > 1e-6) {
            yawStep = (float) (Math.round(yawStep / gcd) * gcd);
            pitchStep = (float) (Math.round(pitchStep / gcd) * gcd);
        }

        player.setYaw(player.getYaw() + yawStep);
        player.setPitch(MathHelper.clamp(player.getPitch() + pitchStep, -90.0f, 90.0f));

        float remainingYaw = Math.abs(MathHelper.wrapDegrees(targetYaw - player.getYaw()));
        float remainingPitch = Math.abs(MathHelper.clamp(targetPitch, -90.0f, 90.0f) - player.getPitch());

        return remainingYaw <= config.aimToleranceDeg && remainingPitch <= config.aimToleranceDeg;
    }
}
