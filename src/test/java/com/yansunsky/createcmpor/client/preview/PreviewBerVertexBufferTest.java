package com.yansunsky.createcmpor.client.preview;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import java.util.ArrayList;
import java.util.List;

/**
 * 无 OpenGL 上下文的纯 JVM 验证：BER 顶点收集、姿态/光照回放、逐顶点默认值与共享预算。
 * 由 {@code verifyPreviewBerBuffers} 以普通 main 运行。
 */
public final class PreviewBerVertexBufferTest {
    private static final int NO_OVERLAY = 0x000A0000;
    private static int checks;

    private PreviewBerVertexBufferTest() {
    }

    public static void main(String[] args) {
        defaultsAndPerVertexReset();
        fullFieldsAndIntegerColorReplay();
        bulkOverloadRecordsAllFields();
        poseTransformsPositionAndNormal();
        lightMergeIsComponentWise();
        growBeyondInitialCapacity();
        budgetIsSharedAcrossBuffers();
        zeroBudgetRejectsImmediately();
        System.out.println("PreviewBerVertexBufferTest: " + checks + " checks passed");
    }

    private static void defaultsAndPerVertexReset() {
        PreviewBerVertexBuffer buffer = new PreviewBerVertexBuffer(8);
        buffer.addVertex(1.0F, 2.0F, 3.0F);
        buffer.setColor(0x80402010);
        buffer.setUv(0.25F, 0.75F);
        buffer.setOverlay(0x000B000C);
        buffer.setLight(0x00120034);
        buffer.setNormal(0.0F, 1.0F, 0.0F);
        buffer.addVertex(4.0F, 5.0F, 6.0F);
        check(buffer.vertexCount() == 2, "two vertices captured");

        RecordingConsumer out = replay(buffer, identity(), 0x00A000B0);
        check(out.vertices.size() == 2, "two vertices replayed");
        Vertex first = out.vertices.get(0);
        check(first.x == 1.0F && first.y == 2.0F && first.z == 3.0F, "first position");
        check(first.color == 0x80402010, "first ARGB color preserved");
        check(first.u == 0.25F && first.v == 0.75F, "first UV preserved");
        check(first.overlay == 0x000B000C, "first overlay preserved");
        check(first.light == 0x00A000B0, "first light takes max with frame light");
        check(first.nx == 0.0F && first.ny == 1.0F && first.nz == 0.0F, "first normal preserved");

        Vertex second = out.vertices.get(1);
        check(second.x == 4.0F && second.y == 5.0F && second.z == 6.0F, "second position");
        check(second.color == 0xFFFFFFFF, "second vertex color resets to white");
        check(second.u == 0.0F && second.v == 0.0F, "second vertex UV resets to zero");
        check(second.overlay == NO_OVERLAY, "second vertex overlay resets to NO_OVERLAY");
        check(second.light == 0x00A000B0, "second vertex light defaults to zero then frame light");
        check(second.nx == 0.0F && second.ny == 1.0F && second.nz == 0.0F, "second normal resets to up");
    }

    private static void fullFieldsAndIntegerColorReplay() {
        PreviewBerVertexBuffer buffer = new PreviewBerVertexBuffer(4);
        buffer.addVertex(-1.5F, 0.0F, 2.5F);
        buffer.setColor(0x01020304);
        buffer.setUv(1.0F, 0.0F);
        buffer.setUv1(0x0102, 0x0304);
        buffer.setUv2(0x0506, 0x0708);
        buffer.setNormal(0.0F, -1.0F, 0.0F);

        RecordingConsumer out = replay(buffer, identity(), 0);
        Vertex vertex = out.only();
        check(vertex.x == -1.5F && vertex.z == 2.5F, "negative coordinates preserved");
        check(vertex.color == 0x01020304, "alpha and channels replayed through int ARGB setter");
        check(vertex.u == 1.0F && vertex.v == 0.0F, "uv via float setter");
        check(vertex.overlay == 0x03040102, "setUv1 packs u low / v high like OverlayTexture");
        check(vertex.light == 0x07080506, "setUv2 packs u low / v high like LightTexture");
        check(vertex.ny == -1.0F, "down-facing normal preserved");
    }

    private static void bulkOverloadRecordsAllFields() {
        PreviewBerVertexBuffer buffer = new PreviewBerVertexBuffer(4);
        buffer.addVertex(0.5F, 0.25F, 0.75F, 0x80706050, 0.125F, 0.875F,
                0x00010002, 0x00030004, 0.0F, 0.0F, 1.0F);
        RecordingConsumer out = replay(buffer, identity(), 0);
        Vertex vertex = out.only();
        check(vertex.x == 0.5F && vertex.y == 0.25F && vertex.z == 0.75F, "bulk position");
        check(vertex.color == 0x80706050, "bulk color");
        check(vertex.u == 0.125F && vertex.v == 0.875F, "bulk uv");
        check(vertex.overlay == 0x00010002, "bulk overlay");
        check(vertex.light == 0x00030004, "bulk light");
        check(vertex.nz == 1.0F, "bulk normal");
    }

    private static void poseTransformsPositionAndNormal() {
        PreviewBerVertexBuffer buffer = new PreviewBerVertexBuffer(4);
        PoseStack capture = new PoseStack();
        capture.translate(10.0F, 20.0F, 30.0F);
        capture.scale(2.0F, 2.0F, 2.0F);
        buffer.addVertex(capture.last(), 1.0F, 2.0F, 3.0F);
        buffer.setNormal(capture.last(), 1.0F, 0.0F, 0.0F);

        PoseStack preview = new PoseStack();
        preview.translate(1.0F, 0.0F, 0.0F);
        preview.scale(0.5F, 0.5F, 0.5F);
        RecordingConsumer out = new RecordingConsumer();
        buffer.render(preview.last(), out, 0);
        Vertex vertex = out.only();
        // capture: translate(10,20,30) + scale(2) -> (12,24,36); preview: scale(0.5) + translate(1,0,0) -> (7,12,18)
        check(vertex.x == 7.0F && vertex.y == 12.0F && vertex.z == 18.0F,
                "position receives capture pose then preview pose, got " + vertex.x + "," + vertex.y + "," + vertex.z);
        assertClose(vertex.nx, 1.0F, "normal transformed by capture pose");
        assertClose(vertex.ny, 0.0F, "normal y");
        assertClose(vertex.nz, 0.0F, "normal z");
    }

    private static void lightMergeIsComponentWise() {
        // LightTexture.pack(block, sky) = (block << 4) | (sky << 20)
        check(PreviewBerVertexBuffer.maxLight(0x000000F0, 0x00F00000) == 0x00F000F0,
                "block max and sky max must not compare numerically as whole ints");
        check(PreviewBerVertexBuffer.maxLight(0x00700050, 0x00200090) == 0x00700090,
                "block 5->9 and sky 7->7");
        check(PreviewBerVertexBuffer.maxLight(0x00000000, 0x00F000F0) == 0x00F000F0,
                "zero baked light falls back to frame light");
        check(PreviewBerVertexBuffer.maxLight(0x00F000F0, 0x00000000) == 0x00F000F0,
                "emissive baked light survives dark frame");

        PreviewBerVertexBuffer buffer = new PreviewBerVertexBuffer(2);
        buffer.addVertex(0, 0, 0);
        buffer.setLight(0x00120034);
        RecordingConsumer out = replay(buffer, identity(), 0x00A000B0);
        check(out.only().light == 0x00A000B0, "replay merges baked and frame light component-wise");
    }

    private static void growBeyondInitialCapacity() {
        PreviewBerVertexBuffer buffer = new PreviewBerVertexBuffer(200);
        for (int i = 0; i < 150; i++) {
            buffer.addVertex(i, i + 0.5F, -i);
            buffer.setColor(0xFF000000 | i);
            buffer.setLight(i);
        }
        check(buffer.vertexCount() == 150, "capacity grows beyond initial 64");
        RecordingConsumer out = replay(buffer, identity(), 0);
        check(out.vertices.size() == 150, "all grown vertices replay");
        Vertex last = out.vertices.get(149);
        check(last.x == 149.0F && last.y == 149.5F && last.z == -149.0F, "grown vertex position");
        check(last.color == (0xFF000000 | 149), "grown vertex color");
        check(last.light == 149, "grown vertex light");
    }

    private static void budgetIsSharedAcrossBuffers() {
        int[] used = new int[1];
        PreviewBerVertexBuffer first = new PreviewBerVertexBuffer(used, 3);
        PreviewBerVertexBuffer second = new PreviewBerVertexBuffer(used, 3);
        first.addVertex(0, 0, 0);
        first.addVertex(0, 0, 0);
        second.addVertex(0, 0, 0);
        check(used[0] == 3, "shared counter sums all layers");
        expectBudgetExceeded(first::addVertex, "shared budget rejects fourth vertex from first buffer");
        expectBudgetExceeded(second::addVertex, "shared budget rejects fourth vertex from second buffer");
        check(first.vertexCount() == 2 && second.vertexCount() == 1 && used[0] == 3,
                "rejected vertex does not change counts");
    }

    private static void zeroBudgetRejectsImmediately() {
        PreviewBerVertexBuffer buffer = new PreviewBerVertexBuffer(0);
        expectBudgetExceeded(buffer::addVertex, "zero budget rejects first vertex");
        check(buffer.isEmpty() && buffer.vertexCount() == 0, "rejected vertex leaves buffer empty");
    }

    private interface VertexWrite {
        void write(float x, float y, float z);
    }

    private static void expectBudgetExceeded(VertexWrite write, String message) {
        try {
            write.write(0.0F, 0.0F, 0.0F);
        } catch (IllegalStateException expected) {
            check("preview BER vertex budget exceeded".equals(expected.getMessage()), message + " with message");
            return;
        }
        throw new AssertionError(message + ": expected IllegalStateException");
    }

    private static PoseStack identity() {
        return new PoseStack();
    }

    private static RecordingConsumer replay(PreviewBerVertexBuffer buffer, PoseStack pose, int packedLight) {
        RecordingConsumer out = new RecordingConsumer();
        buffer.render(pose.last(), out, packedLight);
        return out;
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static void assertClose(float actual, float expected, String message) {
        check(Math.abs(actual - expected) < 1.0E-5F, message + " (actual=" + actual + ", expected=" + expected + ")");
    }

    private static final class Vertex {
        float x;
        float y;
        float z;
        float nx;
        float ny;
        float nz;
        float u;
        float v;
        int color;
        int overlay;
        int light;
    }

    /** 模拟目标 VertexConsumer：只记录真正收到的数据，默认方法走 Minecraft 自己的实现。 */
    private static final class RecordingConsumer implements VertexConsumer {
        private final List<Vertex> vertices = new ArrayList<>();

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            Vertex vertex = new Vertex();
            vertex.x = x;
            vertex.y = y;
            vertex.z = z;
            vertex.color = 0;
            vertex.overlay = 0;
            vertex.light = 0;
            vertices.add(vertex);
            return this;
        }

        private Vertex last() {
            if (vertices.isEmpty()) throw new AssertionError("setter called before addVertex");
            return vertices.get(vertices.size() - 1);
        }

        @Override
        public VertexConsumer setColor(int red, int green, int blue, int alpha) {
            last().color = ((alpha & 0xFF) << 24) | ((red & 0xFF) << 16) | ((green & 0xFF) << 8) | (blue & 0xFF);
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            Vertex vertex = last();
            vertex.u = u;
            vertex.v = v;
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return setOverlay((u & 0xFFFF) | ((v & 0xFFFF) << 16));
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return setLight((u & 0xFFFF) | ((v & 0xFFFF) << 16));
        }

        @Override
        public VertexConsumer setOverlay(int packedOverlay) {
            last().overlay = packedOverlay;
            return this;
        }

        @Override
        public VertexConsumer setLight(int packedLight) {
            last().light = packedLight;
            return this;
        }

        @Override
        public VertexConsumer setNormal(float normalX, float normalY, float normalZ) {
            Vertex vertex = last();
            vertex.nx = normalX;
            vertex.ny = normalY;
            vertex.nz = normalZ;
            return this;
        }

        Vertex only() {
            check(vertices.size() == 1, "exactly one vertex replayed");
            return vertices.get(0);
        }
    }
}
