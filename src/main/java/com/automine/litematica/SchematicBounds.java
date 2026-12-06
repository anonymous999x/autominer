package com.automine.litematica;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3i;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Reads active Litematica bounding boxes reliably across 1.21.x Litematica builds.
 * Supports all enabled Schematic Placements (sub-regions, enclosing boxes, or origin+size)
 * and falls back to the active Area Selection box if no placement box is exposed.
 */
public class SchematicBounds {

    public record IntBox(int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
        public boolean contains(int x, int y, int z) {
            return x >= minX && x <= maxX
                    && y >= minY && y <= maxY
                    && z >= minZ && z <= maxZ;
        }

        public boolean contains(BlockPos pos) {
            return pos != null && contains(pos.getX(), pos.getY(), pos.getZ());
        }
    }

    private volatile List<IntBox> boxes = Collections.emptyList();
    private long lastRefreshMs = 0L;

    public void refreshIfNeeded() {
        long now = System.currentTimeMillis();
        long interval = boxes.isEmpty() ? 250L : 500L;
        if (now - lastRefreshMs < interval) {
            return;
        }
        lastRefreshMs = now;
        forceRefresh();
    }

    public void forceRefresh() {
        List<IntBox> found = new ArrayList<>();
        try {
            Class<?> dataManagerClass = Class.forName("fi.dy.masa.litematica.data.DataManager");

            // 1. Read all enabled Schematic Placements
            Object placementManager = invokeStaticNoArg(dataManagerClass, "getSchematicPlacementManager");
            if (placementManager != null) {
                List<Object> placements = new ArrayList<>();
                collectPlacements(invokeNoArg(placementManager, "getAllSchematicsPlacements"), placements);
                collectPlacements(invokeNoArg(placementManager, "getAllSchematicPlacements"), placements);
                collectPlacements(invokeNoArg(placementManager, "getVisibleSchematicPlacements"), placements);

                Object selected = invokeNoArg(placementManager, "getSelectedSchematicPlacement");
                if (selected != null && !placements.contains(selected)) {
                    placements.add(selected);
                }

                for (Object placement : placements) {
                    Object enabledObj = invokeNoArg(placement, "isEnabled");
                    if (enabledObj instanceof Boolean b && !b) {
                        continue;
                    }
                    extractPlacementBoxes(placement, found);
                }
            }

            // 2. Fallback: read active Area Selection box if placement boxes were empty
            if (found.isEmpty()) {
                Object selectionManager = invokeStaticNoArg(dataManagerClass, "getSelectionManager");
                if (selectionManager != null) {
                    Object currentSelection = invokeNoArg(selectionManager, "getCurrentSelection");
                    if (currentSelection != null) {
                        collectBoxesFromObject(invokeNoArg(currentSelection, "getAllSubRegionBoxes"), found);
                        if (found.isEmpty()) {
                            collectBoxesFromObject(invokeNoArg(currentSelection, "getSelectedSubRegionBox"), found);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // Keep previously valid boxes empty safely if Litematica is not loaded
        }

        this.boxes = found.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(found);
    }

    public boolean hasBounds() {
        return !boxes.isEmpty();
    }

    public List<IntBox> getBoxes() {
        return boxes;
    }

    public boolean contains(BlockPos pos) {
        return pos != null && contains(pos.getX(), pos.getY(), pos.getZ());
    }

    public boolean isInside(BlockPos pos) {
        return contains(pos);
    }

    public boolean contains(int x, int y, int z) {
        for (IntBox box : boxes) {
            if (box.contains(x, y, z)) {
                return true;
            }
        }
        return false;
    }

    private void extractPlacementBoxes(Object placement, List<IntBox> out) {
        int before = out.size();

        // Try direct 0-arg sub-region map/collection
        collectBoxesFromObject(invokeNoArg(placement, "getAllSubRegionBoxes"), out);
        if (out.size() > before) {
            return;
        }

        // Try 1-arg getSubRegionBoxes(RequiredEnabled) using PLACEMENT_ENABLED or ANY
        for (Method method : placement.getClass().getMethods()) {
            if (!method.getName().equals("getSubRegionBoxes") || method.getParameterCount() != 1) {
                continue;
            }
            Class<?> paramType = method.getParameterTypes()[0];
            if (!paramType.isEnum()) {
                continue;
            }
            Object chosenEnum = pickRequiredEnabledEnum(paramType.getEnumConstants());
            if (chosenEnum != null) {
                try {
                    collectBoxesFromObject(method.invoke(placement, chosenEnum), out);
                    if (out.size() > before) {
                        return;
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        // Try enclosing box (both classic Litematica typo "getEclosingBox" and "getEnclosingBox")
        collectBoxesFromObject(invokeNoArg(placement, "getEclosingBox"), out);
        if (out.size() > before) {
            return;
        }
        collectBoxesFromObject(invokeNoArg(placement, "getEnclosingBox"), out);
        if (out.size() > before) {
            return;
        }

        // Last-resort fallback: placement origin + schematic total size
        Object originObj = invokeNoArg(placement, "getOrigin");
        Object schematicObj = invokeNoArg(placement, "getSchematic");
        if (originObj instanceof Vec3i origin && schematicObj != null) {
            Object sizeObj = invokeNoArg(schematicObj, "getTotalSize");
            if (sizeObj instanceof Vec3i size && size.getX() > 0 && size.getY() > 0 && size.getZ() > 0) {
                addBoxUnique(
                        out,
                        origin.getX(),
                        origin.getX() + size.getX() - 1,
                        origin.getY(),
                        origin.getY() + size.getY() - 1,
                        origin.getZ(),
                        origin.getZ() + size.getZ() - 1
                );
            }
        }
    }

    private Object pickRequiredEnabledEnum(Object[] constants) {
        if (constants == null || constants.length == 0) {
            return null;
        }
        for (Object c : constants) {
            if ("PLACEMENT_ENABLED".equals(c.toString())) {
                return c;
            }
        }
        for (Object c : constants) {
            if ("ANY".equals(c.toString())) {
                return c;
            }
        }
        return constants[0];
    }

    private void collectPlacements(Object result, List<Object> out) {
        if (result instanceof Collection<?> col) {
            for (Object item : col) {
                if (item != null && !out.contains(item)) {
                    out.add(item);
                }
            }
        }
    }

    private void collectBoxesFromObject(Object obj, List<IntBox> out) {
        if (obj == null) {
            return;
        }
        if (obj instanceof Map<?, ?> map) {
            for (Object val : map.values()) {
                collectBoxesFromObject(val, out);
            }
            return;
        }
        if (obj instanceof Collection<?> col) {
            for (Object item : col) {
                collectBoxesFromObject(item, out);
            }
            return;
        }

        // Litematica Box: getPos1() and getPos2()
        Object p1 = invokeNoArg(obj, "getPos1");
        Object p2 = invokeNoArg(obj, "getPos2");
        if (p1 instanceof Vec3i v1 && p2 instanceof Vec3i v2) {
            addBoxUnique(out, v1.getX(), v2.getX(), v1.getY(), v2.getY(), v1.getZ(), v2.getZ());
            return;
        }

        // IntBoundingBox / BlockBox: minX..maxZ methods or fields
        Integer minX = readIntProp(obj, "minX", "getMinX");
        Integer maxX = readIntProp(obj, "maxX", "getMaxX");
        Integer minY = readIntProp(obj, "minY", "getMinY");
        Integer maxY = readIntProp(obj, "maxY", "getMaxY");
        Integer minZ = readIntProp(obj, "minZ", "getMinZ");
        Integer maxZ = readIntProp(obj, "maxZ", "getMaxZ");
        if (minX != null && maxX != null && minY != null && maxY != null && minZ != null && maxZ != null) {
            addBoxUnique(out, minX, maxX, minY, maxY, minZ, maxZ);
        }
    }

    private void addBoxUnique(List<IntBox> out, int x1, int x2, int y1, int y2, int z1, int z2) {
        IntBox box = new IntBox(
                Math.min(x1, x2), Math.max(x1, x2),
                Math.min(y1, y2), Math.max(y1, y2),
                Math.min(z1, z2), Math.max(z1, z2)
        );
        if (!out.contains(box)) {
            out.add(box);
        }
    }

    private Object invokeStaticNoArg(Class<?> clazz, String methodName) {
        try {
            Method m = clazz.getMethod(methodName);
            return m.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Object invokeNoArg(Object target, String methodName) {
        if (target == null) {
            return null;
        }
        try {
            Method m = target.getClass().getMethod(methodName);
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Integer readIntProp(Object target, String fieldOrMethodName, String getterName) {
        Object val = invokeNoArg(target, getterName);
        if (val instanceof Number n) {
            return n.intValue();
        }
        val = invokeNoArg(target, fieldOrMethodName);
        if (val instanceof Number n) {
            return n.intValue();
        }
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(fieldOrMethodName);
                f.setAccessible(true);
                Object fv = f.get(target);
                if (fv instanceof Number n) {
                    return n.intValue();
                }
                return null;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }
}
