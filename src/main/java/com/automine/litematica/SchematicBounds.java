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
 * Reads active Litematica bounding boxes reliably across 1.21.x builds.
 * Supports enabled/visible Schematic Placements (via rotated/mirrored sub-region boxes)
 * and falls back to the active Litematica Area Selection box.
 */
public class SchematicBounds {

    public enum SourceType {
        NONE,
        PLACEMENT,
        SELECTION
    }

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
    private volatile SourceType sourceType = SourceType.NONE;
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
        SourceType detectedSource = SourceType.NONE;

        try {
            Class<?> dataManagerClass = Class.forName("fi.dy.masa.litematica.data.DataManager");

            // 1. Read active enabled & visible Schematic Placements
            Object placementManager = invokeStaticNoArg(dataManagerClass, "getSchematicPlacementManager");
            if (placementManager != null) {
                List<Object> placements = new ArrayList<>();
                Object selected = invokeNoArg(placementManager, "getSelectedSchematicPlacement");
                if (selected != null) {
                    placements.add(selected);
                }
                collectPlacements(invokeNoArg(placementManager, "getVisibleSchematicPlacements"), placements);
                collectPlacements(invokeNoArg(placementManager, "getAllSchematicsPlacements"), placements);
                collectPlacements(invokeNoArg(placementManager, "getAllSchematicPlacements"), placements);

                for (Object placement : placements) {
                    Object enabledObj = invokeNoArg(placement, "isEnabled");
                    if (enabledObj instanceof Boolean b && !b) {
                        continue;
                    }
                    Object renderingObj = invokeNoArg(placement, "isRenderingEnabled");
                    if (renderingObj instanceof Boolean b && !b) {
                        continue;
                    }
                    extractPlacementBoxes(placement, found);
                }

                if (!found.isEmpty()) {
                    detectedSource = SourceType.PLACEMENT;
                }
            }

            // 2. Fallback: read active Litematica Area Selection box (stick selection)
            if (found.isEmpty()) {
                Object selectionManager = invokeStaticNoArg(dataManagerClass, "getSelectionManager");
                if (selectionManager != null) {
                    Object currentSelection = invokeNoArg(selectionManager, "getCurrentSelection");
                    if (currentSelection != null) {
                        collectBoxesFromObject(invokeNoArg(currentSelection, "getAllSubRegionBoxes"), found);
                        if (found.isEmpty()) {
                            collectBoxesFromObject(invokeNoArg(currentSelection, "getSelectedSubRegionBox"), found);
                        }
                        if (!found.isEmpty()) {
                            detectedSource = SourceType.SELECTION;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // Keep boxes empty safely if Litematica is unavailable
        }

        if (found.isEmpty()) {
            this.boxes = Collections.emptyList();
            this.sourceType = SourceType.NONE;
        } else {
            this.boxes = Collections.unmodifiableList(found);
            this.sourceType = detectedSource;
        }
    }

    public boolean hasBounds() {
        return !boxes.isEmpty();
    }

    public SourceType getSourceType() {
        return sourceType;
    }

    public List<IntBox> getBoxes() {
        return boxes;
    }

    public String getDebugSummary() {
        if (boxes.isEmpty()) {
            return "NONE";
        }
        IntBox b = boxes.get(0);
        String tag = (sourceType == SourceType.SELECTION) ? "Area" : "Schematic";
        String extra = boxes.size() > 1 ? (" +" + (boxes.size() - 1)) : "";
        return tag + " (" + b.minX() + "," + b.minY() + "," + b.minZ()
                + " -> " + b.maxX() + "," + b.maxY() + "," + b.maxZ() + ")" + extra;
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

        // 1. Verified Litematica 1.21 method: getSubRegionBoxes(RequiredEnabled.PLACEMENT_ENABLED)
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

        // 2. Direct 0-arg sub-region boxes
        collectBoxesFromObject(invokeNoArg(placement, "getAllSubRegionBoxes"), out);
        if (out.size() > before) {
            return;
        }

        // 3. Enclosing box (already rotated & mirrored by Litematica)
        collectBoxesFromObject(invokeNoArg(placement, "getEclosingBox"), out);
        if (out.size() > before) {
            return;
        }
        collectBoxesFromObject(invokeNoArg(placement, "getEnclosingBox"), out);
        if (out.size() > before) {
            return;
        }

        // 4. Only use origin + size when there is NO rotation and NO mirror (prevents shifted boxes)
        Object rot = invokeNoArg(placement, "getRotation");
        Object mir = invokeNoArg(placement, "getMirror");
        boolean noTransform = (rot == null || "NONE".equals(rot.toString()))
                && (mir == null || "NONE".equals(mir.toString()));
        if (noTransform) {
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

        // IntBoundingBox / BlockBox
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
