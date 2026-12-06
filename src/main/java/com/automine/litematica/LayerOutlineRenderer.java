package com.automine.litematica;

import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.minecraft.client.render.RenderLayers;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Draws orange square/rectangular layer frames around every schematic layer
 * that still contains blocks needing clearing, highlighting the active top layer.
 */
public class LayerOutlineRenderer {

    public static void register(
            BooleanSupplier enabledSupplier,
            Supplier<List<SchematicScanner.PendingLayerBox>> layersSupplier,
            Supplier<BlockPos> targetBlockSupplier
    ) {
        WorldRenderEvents.BEFORE_DEBUG_RENDER.register(context ->
                render(context, enabledSupplier, layersSupplier, targetBlockSupplier));
    }

    private static void render(
            WorldRenderContext context,
            BooleanSupplier enabledSupplier,
            Supplier<List<SchematicScanner.PendingLayerBox>> layersSupplier,
            Supplier<BlockPos> targetBlockSupplier
    ) {
        if (!enabledSupplier.getAsBoolean()) {
            return;
        }

        List<SchematicScanner.PendingLayerBox> layers = layersSupplier.get();
        BlockPos targetBlock = targetBlockSupplier.get();
        if ((layers == null || layers.isEmpty()) && targetBlock == null) {
            return;
        }

        MatrixStack matrices = context.matrices();
        VertexConsumerProvider consumers = context.consumers();
        if (matrices == null || consumers == null) {
            return;
        }

        Vec3d camPos = context.worldState().cameraRenderState.pos;
        VertexConsumer lines = consumers.getBuffer(RenderLayers.lines());

        matrices.push();
        matrices.translate(-camPos.x, -camPos.y, -camPos.z);
        MatrixStack.Entry entry = matrices.peek();

        if (layers != null) {
            for (SchematicScanner.PendingLayerBox layer : layers) {
                float minX = layer.minX();
                float maxX = layer.maxX() + 1.0f;
                float minZ = layer.minZ();
                float maxZ = layer.maxZ() + 1.0f;
                float y0 = layer.y() + 0.01f;
                float y1 = layer.y() + 0.99f;

                if (layer.active()) {
                    // Active top layer: bright orange full 1-block-tall square frame
                    drawBox(lines, entry, minX, y0, minZ, maxX, y1, maxZ,
                            1.0f, 0.55f, 0.0f, 1.0f, 3.0f);
                } else {
                    // Remaining lower layers: softer orange flat square outline
                    drawSquare(lines, entry, minX, y0, minZ, maxX, maxZ,
                            1.0f, 0.40f, 0.0f, 0.55f, 1.5f);
                }
            }
        }

        // Highlight the specific target/walk block in bright gold-orange
        if (targetBlock != null) {
            drawBox(lines, entry,
                    targetBlock.getX() - 0.01f, targetBlock.getY() - 0.01f, targetBlock.getZ() - 0.01f,
                    targetBlock.getX() + 1.01f, targetBlock.getY() + 1.01f, targetBlock.getZ() + 1.01f,
                    1.0f, 0.78f, 0.10f, 1.0f, 3.5f);
        }

        matrices.pop();
    }

    private static void drawBox(
            VertexConsumer consumer, MatrixStack.Entry entry,
            float x1, float y1, float z1, float x2, float y2, float z2,
            float r, float g, float b, float a, float width
    ) {
        // Bottom square
        drawSquare(consumer, entry, x1, y1, z1, x2, z2, r, g, b, a, width);
        // Top square
        drawSquare(consumer, entry, x1, y2, z1, x2, z2, r, g, b, a, width);
        // 4 vertical corner pillars
        addLine(consumer, entry, x1, y1, z1, x1, y2, z1, r, g, b, a, width);
        addLine(consumer, entry, x2, y1, z1, x2, y2, z1, r, g, b, a, width);
        addLine(consumer, entry, x2, y1, z2, x2, y2, z2, r, g, b, a, width);
        addLine(consumer, entry, x1, y1, z2, x1, y2, z2, r, g, b, a, width);
    }

    private static void drawSquare(
            VertexConsumer consumer, MatrixStack.Entry entry,
            float x1, float y, float z1, float x2, float z2,
            float r, float g, float b, float a, float width
    ) {
        addLine(consumer, entry, x1, y, z1, x2, y, z1, r, g, b, a, width);
        addLine(consumer, entry, x2, y, z1, x2, y, z2, r, g, b, a, width);
        addLine(consumer, entry, x2, y, z2, x1, y, z2, r, g, b, a, width);
        addLine(consumer, entry, x1, y, z2, x1, y, z1, r, g, b, a, width);
    }

    private static void addLine(
            VertexConsumer consumer, MatrixStack.Entry entry,
            float x1, float y1, float z1, float x2, float y2, float z2,
            float r, float g, float b, float a, float width
    ) {
        float dx = x2 - x1;
        float dy = y2 - y1;
        float dz = z2 - z1;
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1e-6f) {
            return;
        }
        float nx = dx / len;
        float ny = dy / len;
        float nz = dz / len;

        consumer.vertex(entry, x1, y1, z1).color(r, g, b, a).normal(entry, nx, ny, nz).lineWidth(width);
        consumer.vertex(entry, x2, y2, z2).color(r, g, b, a).normal(entry, nx, ny, nz).lineWidth(width);
    }
}
