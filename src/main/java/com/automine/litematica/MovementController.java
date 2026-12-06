package com.automine.litematica;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.fluid.Fluids;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;

/**
 * Walks the player smoothly toward out-of-reach 3x3 centers (or cleanup blocks)
 * inside the Litematica schematic using native movement keys, with lava/drop
 * checks and automatic strafe/jump anti-stuck recovery.
 */
public class MovementController {

    public enum MoveResult {
        WALKING,
        ARRIVED,
        BLOCKED_HAZARD,
        STUCK
    }

    private boolean controllingKeys = false;
    private double lastX = Double.NaN;
    private double lastZ = Double.NaN;
    private int stuckTicks = 0;
    private int strafeTicks = 0;
    private boolean strafeLeft = true;

    public MoveResult walkTowards(
            MinecraftClient client,
            BlockPos targetPos,
            AutoMineConfig config,
            double stopDistance
    ) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || targetPos == null) {
            stop(client);
            return MoveResult.ARRIVED;
        }

        double dx = (targetPos.getX() + 0.5) - player.getX();
        double dz = (targetPos.getZ() + 0.5) - player.getZ();
        double horizDistSq = dx * dx + dz * dz;

        if (horizDistSq <= stopDistance * stopDistance) {
            stop(client);
            return MoveResult.ARRIVED;
        }

        // Smoothly turn yaw toward the target center
        float targetYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float currentYaw = player.getYaw();
        float deltaYaw = MathHelper.wrapDegrees(targetYaw - currentYaw);
        float maxStep = Math.max(10.0f, config.maxRotationStepDeg);
        float clampedDelta = MathHelper.clamp(deltaYaw, -maxStep, maxStep);
        player.setYaw(currentYaw + clampedDelta);

        // Wait until roughly facing the destination before walking forward
        if (Math.abs(deltaYaw) > 35.0f) {
            setKeys(client, false, false, false, false, false);
            return MoveResult.WALKING;
        }

        // Track horizontal progress to detect getting stuck against walls/corners
        if (!Double.isNaN(lastX) && !Double.isNaN(lastZ)) {
            double movedSq = (player.getX() - lastX) * (player.getX() - lastX)
                    + (player.getZ() - lastZ) * (player.getZ() - lastZ);
            if (movedSq < 0.0025) {
                stuckTicks++;
                if (stuckTicks == 15 || stuckTicks == 32) {
                    strafeTicks = 10;
                    strafeLeft = !strafeLeft;
                }
                if (stuckTicks >= 55) {
                    stop(client);
                    return MoveResult.STUCK;
                }
            } else {
                stuckTicks = 0;
            }
        }
        lastX = player.getX();
        lastZ = player.getZ();

        double horizDist = Math.sqrt(horizDistSq);
        double stepX = player.getX() + (dx / horizDist) * 0.85;
        double stepZ = player.getZ() + (dz / horizDist) * 0.85;
        BlockPos aheadFoot = BlockPos.ofFloored(stepX, player.getY(), stepZ);

        // Safety check: stop before lava, fire, or magma
        if (isHazard(client, aheadFoot)
                || isHazard(client, aheadFoot.down())
                || isHazard(client, aheadFoot.down(2))) {
            setKeys(client, false, false, false, false, true);
            return MoveResult.BLOCKED_HAZARD;
        }

        // Allow safe 1-3 block step-downs (zero fall damage); block drops > 3 blocks
        boolean steppingDownToLowerLayer = targetPos.getY() < player.getBlockY() - 1;
        int maxSafeDrop = steppingDownToLowerLayer ? 3 : 2;
        if (isUnsafeDrop(client, aheadFoot, maxSafeDrop)) {
            setKeys(client, false, false, false, false, true);
            return MoveResult.BLOCKED_HAZARD;
        }

        // Auto-jump over 1-block solid ledges if headroom is clear
        boolean needJump = false;
        if (player.isOnGround() && isSolid(client, aheadFoot)) {
            if (!isSolid(client, aheadFoot.up()) && !isSolid(client, aheadFoot.up(2))) {
                needJump = true;
            }
        }

        boolean goLeft = false;
        boolean goRight = false;
        if (strafeTicks > 0) {
            strafeTicks--;
            goLeft = strafeLeft;
            goRight = !strafeLeft;
            if (player.isOnGround()) {
                needJump = true;
            }
        }

        setKeys(client, true, goLeft, goRight, needJump, false);
        return MoveResult.WALKING;
    }

    public void resetStuck() {
        lastX = Double.NaN;
        lastZ = Double.NaN;
        stuckTicks = 0;
        strafeTicks = 0;
    }

    public void stop(MinecraftClient client) {
        resetStuck();
        if (controllingKeys && client != null && client.options != null) {
            client.options.forwardKey.setPressed(false);
            client.options.backKey.setPressed(false);
            client.options.leftKey.setPressed(false);
            client.options.rightKey.setPressed(false);
            client.options.jumpKey.setPressed(false);
            client.options.sneakKey.setPressed(false);
            controllingKeys = false;
        }
    }

    private void setKeys(
            MinecraftClient client,
            boolean forward,
            boolean left,
            boolean right,
            boolean jump,
            boolean sneak
    ) {
        client.options.forwardKey.setPressed(forward);
        client.options.leftKey.setPressed(left);
        client.options.rightKey.setPressed(right);
        client.options.jumpKey.setPressed(jump);
        client.options.sneakKey.setPressed(sneak);
        controllingKeys = forward || left || right || jump || sneak;
    }

    private boolean isSolid(MinecraftClient client, BlockPos pos) {
        BlockState state = client.world.getBlockState(pos);
        return !state.isAir() && !state.getCollisionShape(client.world, pos).isEmpty();
    }

    private boolean isHazard(MinecraftClient client, BlockPos pos) {
        BlockState state = client.world.getBlockState(pos);
        return state.getFluidState().isOf(Fluids.LAVA)
                || state.isOf(Blocks.LAVA)
                || state.isOf(Blocks.FIRE)
                || state.isOf(Blocks.SOUL_FIRE)
                || state.isOf(Blocks.MAGMA_BLOCK);
    }

    private boolean isUnsafeDrop(MinecraftClient client, BlockPos aheadFoot, int maxSafeDrop) {
        for (int depth = 0; depth <= maxSafeDrop; depth++) {
            if (isSolid(client, aheadFoot.down(depth))) {
                return false;
            }
        }
        return true;
    }
}
