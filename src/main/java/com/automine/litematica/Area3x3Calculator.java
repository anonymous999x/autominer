package com.automine.litematica;

import fi.dy.masa.litematica.world.WorldSchematic;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.ArrayList;
import java.util.List;

/**
 * Computes the 9-block 3x3 mining plane based on the hit block face (Direction),
 * validates strict anti-overmine against the Litematica schematic, and checks lava hazards.
 */
public class Area3x3Calculator {

    /**
     * Returns the 9 BlockPos coordinates broken by a 3x3 pickaxe when hitting the given face
     * of the center block.
     */
    public static List<BlockPos> get3x3Plane(BlockPos center, Direction hitSide) {
        List<BlockPos> area = new ArrayList<>(9);
        Direction.Axis axis = hitSide.getAxis();

        for (int a = -1; a <= 1; a++) {
            for (int b = -1; b <= 1; b++) {
                BlockPos pos = switch (axis) {
                    case Y -> center.add(a, 0, b); // Horizontal 3x3 (UP / DOWN)
                    case Z -> center.add(a, b, 0); // Vertical X-Y 3x3 (NORTH / SOUTH)
                    case X -> center.add(0, b, a); // Vertical Z-Y 3x3 (EAST / WEST)
                };
                area.add(pos);
            }
        }
        return area;
    }

    /**
     * Checks if a single block needs to be mined to match the Litematica schematic.
     */
    public static boolean needsClearing(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            BlockPos pos,
            SchematicBounds bounds,
            AutoMineConfig config
    ) {
        if (client.world == null) {
            return false;
        }
        if (config.strictBounds && bounds.hasBounds() && !bounds.contains(pos)) {
            return false;
        }

        BlockState worldState = client.world.getBlockState(pos);
        if (worldState.isAir() || !worldState.getFluidState().isEmpty()) {
            return false;
        }
        if (worldState.getHardness(client.world, pos) < 0) {
            return false;
        }

        BlockState schematicState = schematicWorld.getBlockState(pos);
        return schematicState.isAir() || !worldState.getBlock().equals(schematicState.getBlock());
    }

    /**
     * Evaluates a candidate 3x3 center block and hit face.
     *
     * @return number of clearable blocks (1..9) if the 3x3 swing is completely safe and
     *         does not overmine any schematic-protected block; returns -1 if unsafe or overmining.
     */
    public static int evaluate3x3Center(
            MinecraftClient client,
            WorldSchematic schematicWorld,
            BlockPos center,
            Direction hitSide,
            SchematicBounds bounds,
            AutoMineConfig config
    ) {
        if (client.world == null) {
            return -1;
        }
        if (!needsClearing(client, schematicWorld, center, bounds, config)) {
            return -1;
        }

        List<BlockPos> plane = get3x3Plane(center, hitSide);
        int clearableCount = 0;

        for (BlockPos pos : plane) {
            if (isAdjacentToLava(client, pos)) {
                return -1;
            }

            BlockState worldState = client.world.getBlockState(pos);
            if (worldState.isAir() || !worldState.getFluidState().isEmpty()) {
                continue;
            }
            if (worldState.getHardness(client.world, pos) < 0) {
                continue;
            }

            // Anti-overmine: do not break blocks outside schematic bounds
            if (config.strictBounds && bounds.hasBounds() && !bounds.contains(pos)) {
                return -1;
            }

            BlockState schematicState = schematicWorld.getBlockState(pos);
            boolean matchesSchematic = !schematicState.isAir()
                    && worldState.getBlock().equals(schematicState.getBlock());

            // Anti-overmine: do not break blocks that already match the schematic
            if (matchesSchematic) {
                return -1;
            }

            clearableCount++;
        }

        return clearableCount;
    }

    public static boolean isAdjacentToLava(MinecraftClient client, BlockPos pos) {
        if (client.world == null) {
            return false;
        }
        for (Direction dir : Direction.values()) {
            BlockState neighbor = client.world.getBlockState(pos.offset(dir));
            if (neighbor.isOf(Blocks.LAVA)) {
                return true;
            }
        }
        return false;
    }
}
