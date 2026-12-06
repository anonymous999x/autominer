package com.automine.litematica;

import net.minecraft.util.math.BlockPos;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Safely reads active Litematica placement bounding boxes via reflection so the mod
 * stays compatible across minor Litematica 1.21.11 updates without fragile internal imports.
 */
public class SchematicBounds {

    public record IntBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        public boolean contains(BlockPos pos) {
            return pos.getX() >= minX && pos.getX() <= maxX
                    && pos.getY() >= minY && pos.getY() <= maxY
                    && pos.getZ() >= minZ && pos.getZ() <= maxZ;
        }
    }

    private final List<IntBox> boxes = new ArrayList<>();
    private long lastRefreshMs = 0L;

    public void refreshIfNeeded() {
        long now = System.currentTimeMillis();
        if (now - lastRefreshMs < 1000L) {
            return;
        }
        lastRefreshMs = now;
        boxes.clear();

        try {
            Class<?> dataManagerCls = Class.forName("fi.dy.masa.litematica.data.DataManager");
            Method getPlacementMgr = dataManagerCls.getMethod("getSchematicPlacementManager");
            Object placementMgr = getPlacementMgr.invoke(null);
            if (placementMgr == null) {
                return;
            }

            Method getAllPlacements = placementMgr.getClass().getMethod("getAllSchematicPlacements");
            Object placementsObj = getAllPlacements.invoke(placementMgr);
            if (!(placementsObj instanceof Collection<?> placements)) {
                return;
            }

            for (Object placement : placements) {
                if (placement == null || !isPlacementEnabled(placement)) {
                    continue;
                }
                extractBoxesFromPlacement(placement);
            }
        } catch (Throwable ignored) {
            // Gracefully fall back to unbounded schematic comparison if internal API differs
        }
    }

    public boolean hasBounds() {
        return !boxes.isEmpty();
    }
    public List<IntBox> getBoxes() {
        return boxes;
    }

    public boolean contains(BlockPos pos) {
        if (boxes.isEmpty()) {
            return true;
        }
        for (IntBox box : boxes) {
            if (box.contains(pos)) {
                return true;
            }
        }
        return false;
    }

    private boolean isPlacementEnabled(Object placement) {
        try {
            Method m = placement.getClass().getMethod("isEnabled");
            Object res = m.invoke(placement);
            return !(res instanceof Boolean b) || b;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private void extractBoxesFromPlacement(Object placement) {
        try {
            for (Method m : placement.getClass().getMethods()) {
                if (m.getName().equals("getAllSubRegionBoxes") && m.getParameterCount() == 0) {
                    collectBoxValues(m.invoke(placement));
                    if (!boxes.isEmpty()) {
                        return;
                    }
                }
            }
            for (Method m : placement.getClass().getMethods()) {
                if (m.getName().equals("getSubRegionBoxes") && m.getParameterCount() == 1) {
                    Class<?> paramType = m.getParameterTypes()[0];
                    if (paramType.isEnum()) {
                        Object[] constants = paramType.getEnumConstants();
                        if (constants != null && constants.length > 0) {
                            Object chosen = constants[0];
                            for (Object c : constants) {
                                if (c.toString().contains("PLACEMENT_ENABLED")) {
                                    chosen = c;
                                    break;
                                }
                            }
                            collectBoxValues(m.invoke(placement, chosen));
                            if (!boxes.isEmpty()) {
                                return;
                            }
                        }
                    }
                }
            }
            for (Method m : placement.getClass().getMethods()) {
                if (m.getName().equals("getEclosingBox") || m.getName().equals("getEnclosingBox")) {
                    if (m.getParameterCount() == 0) {
                        addSingleBox(m.invoke(placement));
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void collectBoxValues(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            for (Object val : map.values()) {
                addSingleBox(val);
            }
        } else if (raw instanceof Collection<?> col) {
            for (Object val : col) {
                addSingleBox(val);
            }
        }
    }

    private void addSingleBox(Object boxObj) {
        if (boxObj == null) {
            return;
        }
        try {
            Method getPos1 = boxObj.getClass().getMethod("getPos1");
            Method getPos2 = boxObj.getClass().getMethod("getPos2");
            Object p1Obj = getPos1.invoke(boxObj);
            Object p2Obj = getPos2.invoke(boxObj);
            if (p1Obj instanceof BlockPos p1 && p2Obj instanceof BlockPos p2) {
                boxes.add(new IntBox(
                        Math.min(p1.getX(), p2.getX()),
                        Math.min(p1.getY(), p2.getY()),
                        Math.min(p1.getZ(), p2.getZ()),
                        Math.max(p1.getX(), p2.getX()),
                        Math.max(p1.getY(), p2.getY()),
                        Math.max(p1.getZ(), p2.getZ())
                ));
            }
        } catch (Throwable ignored) {
        }
    }
}
