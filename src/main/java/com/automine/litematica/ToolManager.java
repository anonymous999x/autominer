package com.automine.litematica;

import net.minecraft.block.BlockState;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.item.ItemStack;
import net.minecraft.text.Text;

import java.util.Locale;

/**
 * Manages 3x3 pickaxe detection, automatic switching between 3x3 and 1x1 tools,
 * and tool durability protection.
 */
public class ToolManager {

    /**
     * Finds a usable (non-low-durability) 3x3 pickaxe slot on the hotbar (0..8), or -1 if none found.
     */
    public static int find3x3PickaxeSlot(ClientPlayerEntity player, AutoMineConfig config) {
        if (config.pickaxe3x3Slot >= 0 && config.pickaxe3x3Slot < 9) {
            ItemStack explicit = player.getInventory().getStack(config.pickaxe3x3Slot);
            if (!explicit.isEmpty() && !isLowDurability(explicit, config)) {
                return config.pickaxe3x3Slot;
            }
            return -1;
        }

        for (int slot = 0; slot < 9; slot++) {
            ItemStack stack = player.getInventory().getStack(slot);
            if (stack.isEmpty() || isLowDurability(stack, config)) {
                continue;
            }
            if (is3x3ToolItem(stack, config)) {
                return slot;
            }
        }
        return -1;
    }

    public static boolean is3x3ToolItem(ItemStack stack, AutoMineConfig config) {
        if (stack.isEmpty()) {
            return false;
        }
        String nameLower = stack.getName().getString().toLowerCase(Locale.ROOT);
        for (String kw : config.pickaxe3x3Keywords) {
            if (nameLower.contains(kw.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }

        LoreComponent lore = stack.getOrDefault(DataComponentTypes.LORE, LoreComponent.DEFAULT);
        for (Text line : lore.lines()) {
            String lineLower = line.getString().toLowerCase(Locale.ROOT);
            for (String kw : config.pickaxe3x3Keywords) {
                if (lineLower.contains(kw.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Selects the appropriate hotbar tool for the target.
     *
     * @return true if a safe, valid tool was selected; false if no safe tool is available.
     */
    public static boolean selectToolForTarget(
            ClientPlayerEntity player,
            BlockState targetState,
            boolean use3x3,
            AutoMineConfig config
    ) {
        int slot3x3 = find3x3PickaxeSlot(player, config);

        if (use3x3) {
            if (slot3x3 == -1) {
                return false;
            }
            player.getInventory().setSelectedSlot(slot3x3);
            return true;
        }

        // 1x1 Edge Mode: pick the fastest non-3x3 tool on hotbar to avoid accidental overmining
        int bestSlot = -1;
        float bestSpeed = 0.0f;

        for (int slot = 0; slot < 9; slot++) {
            if (slot == slot3x3) {
                continue;
            }
            ItemStack stack = player.getInventory().getStack(slot);
            if (isLowDurability(stack, config)) {
                continue;
            }
            if (is3x3ToolItem(stack, config)) {
                continue;
            }
            float speed = stack.isEmpty() ? 1.0f : stack.getMiningSpeedMultiplier(targetState);
            if (speed > bestSpeed) {
                bestSpeed = speed;
                bestSlot = slot;
            }
        }

        if (bestSlot != -1) {
            player.getInventory().setSelectedSlot(bestSlot);
            return true;
        }
        return false;
    }

    public static boolean isLowDurability(ItemStack stack, AutoMineConfig config) {
        if (stack.isEmpty() || !stack.isDamageable()) {
            return false;
        }
        int remaining = stack.getMaxDamage() - stack.getDamage();
        return remaining <= config.minToolDurability;
    }
}
