package com.automine.litematica;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.fluid.Fluids;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;

/**
 * Safely walks the player toward out-of-reach blocks on the active layer
 * using native key states (forward/jump/sneak) with basic cliff & lava checks.
 */
public class MovementController {

    public enum MoveResult {
        WALKING,
        ARRIVED,
        BLOCKED_HAZARD
    }

    private boolean controllingKeys = false;

    public MoveResult walkTowards(MinecraftClient client, BlockPos targetPos, AutoMineConfig config) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || targetPos == null) {
            stop(client);
            return MoveResult.ARRIVED;
        }

        double dx = (targetPos.getX() + 0.5) - player.getX();
        double dz = (targetPos.getZ() + 0.5) - player.getZ();
        double horizDistSq = dx * dx + dz * dz;

        if (horizDistSq <= config.walkStopDistance * config.walkStopDistance) {
            stop(client);
            return MoveResult.ARRIVED;
        }

        // Smoothly turn yaw toward the target block
        float targetYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float currentYaw = player.getYaw();
        float deltaYaw = MathHelper.wrapDegrees(targetYaw - currentYaw);
        float maxStep = Math.max(8.0f, config.maxRotationStepDeg);
        float clampedDelta = MathHelper.clamp(deltaYaw, -maxStep, maxStep);
        player.setYaw(currentYaw + clampedDelta);

        // Wait until roughly facing the destination before walking forward
        if (Math.abs(deltaYaw) > 35.0f) {
            setKeys(client, false, false, false);
            return MoveResult.WALKING;
        }

        double horizDist = Math.sqrt(horizDistSq);
        double stepX = player.getX() + (dx / horizDist) * 0.85;
        double stepZ = player.getZ() + (dz / horizDist) * 0.85;
        BlockPos aheadFoot = BlockPos.ofFloored(stepX, player.getY(), stepZ);

        // Safety check: stop before lava, fire, magma, or a deep drop (> 2 blocks)
        if (isHazard(client, aheadFoot) || isHazard(client, aheadFoot.down()) || isHazard(client, aheadFoot.down(2))) {
            setKeys(client, false, false, true);
            return MoveResult.BLOCKED_HAZARD;
        }

        boolean safeDropAllowed = targetPos.getY() < player.getBlockY() - 1;
        if (!safeDropAllowed && isDeepDrop(client, aheadFoot)) {
            setKeys(client, false, false, true);
            return MoveResult.BLOCKED_HAZARD;
        }

        // Auto-jump over 1-block solid obstacles if headroom is clear
        boolean needJump = false;
        if (player.isOnGround() && isSolid(client, aheadFoot)) {
            if (!isSolid(client, aheadFoot.up()) && !isSolid(client, aheadFoot.up(2))) {
                needJump = true;
            }
        }

        setKeys(client, true, needJump, false);
        return MoveResult.WALKING;
    }

    public void stop(MinecraftClient client) {
        if (controllingKeys && client != null && client.options != null) {
            client.options.forwardKey.setPressed(false);
            client.options.jumpKey.setPressed(false);
            client.options.sneakKey.setPressed(false);
            controllingKeys = false;
        }
    }

    private void setKeys(MinecraftClient client, boolean forward, boolean jump, boolean sneak) {
        client.options.forwardKey.setPressed(forward);
        client.options.jumpKey.setPressed(jump);
        client.options.sneakKey.setPressed(sneak);
        controllingKeys = forward || jump || sneak;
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

    private boolean isDeepDrop(MinecraftClient client, BlockPos aheadFoot) {
        // If current block and 2 blocks below are all non-solid, treat as unsafe drop
        return !isSolid(client, aheadFoot)
                && !isSolid(client, aheadFoot.down())
                && !isSolid(client, aheadFoot.down(2));
    }
}
