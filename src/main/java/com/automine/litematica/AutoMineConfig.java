package com.automine.litematica;

import java.util.List;

/**
 * Runtime configuration for Litematica AutoMiner (3x3 center-targeting + 1x1 edge fallback).
 */
public class AutoMineConfig {

    public enum MineMode {
        AUTO,      // Prefer 3x3 center hits when safe, fallback to 1x1 tool for edges
        FORCE_3X3, // Only mine valid 3x3 centers with the 3x3 pickaxe
        FORCE_1X1  // Always mine single blocks with standard 1x1 tools
    }

    public boolean enabled = false;
    public MineMode mode = MineMode.AUTO;

    // -1 = auto-detect via name/lore keywords; 0..8 = explicit hotbar slot
    public int pickaxe3x3Slot = -1;

    // Minimum number of clearable blocks in the 3x3 plane to prefer 3x3 over 1x1
    public int min3x3Score = 2;

    // Restrict mining strictly inside active Litematica placement bounding boxes
    public boolean strictBounds = true;
    // Strictly finish the highest Y layer before mining the next layer down
    public boolean layerByLayer = true;
    // Strictly finish the highest Y layer before mining the next layer down
    public boolean layerByLayer = true;

    // Automatically walk toward the nearest block on the active layer when out of reach
    public boolean autoWalk = true;
    public double walkStopDistance = 2.6;

    // Render orange square outlines around all schematic layers that still need mining
    public boolean renderLayers = true;

    // Vanilla-compliant reach, smooth rotation, durability guard, and delay
    public double maxReach = 4.25;
    public float maxRotationStepDeg = 16.0f;
    public float aimToleranceDeg = 3.0f;
    public int minToolDurability = 15;
    public int minBreakDelayTicks = 2;
    public int maxBreakDelayTicks = 4;

    public List<String> pickaxe3x3Keywords = List.of(
            "3x3", "amethyst", "hammer", "drill", "excavator"
    );
}
