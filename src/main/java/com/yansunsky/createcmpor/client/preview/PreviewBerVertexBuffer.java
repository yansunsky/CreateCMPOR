package com.yansunsky.createcmpor.client.preview;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import org.joml.Matrix4f;

import java.util.Arrays;

/**
 * 离屏收集方块实体渲染器（BER）写入的顶点，烘焙结束后由 {@link PreviewRender} 回放。
 *
 * <p>BER 的顶点格式由各渲染器自己决定（箱子是 NEW_ENTITY，其它模组可能用别的格式），
 * 因此这里不绑定任何 {@code VertexFormat}，只保存回放成 {@code VertexConsumer} 所需的全部语义字段：
 * 位置、颜色、UV、overlay、光照与法线。回放时再交给 {@code MultiBufferSource} 对应 {@code RenderType}
 * 的真正缓冲区，由它按自己的格式打包。
 *
 * <p>默认值与 Minecraft 的惯例一致：白色、UV 0、{@code OverlayTexture.NO_OVERLAY}、光照 0、法线朝上。
 * 捕获时传入的光照是 0，运行期再把顶点自带光照与当前帧 {@code packedLight} 逐分量取 max，
 * 与静态层的处理方式相同。
 */
public final class PreviewBerVertexBuffer implements VertexConsumer {
    /** x, y, z, nx, ny, nz, u, v */
    private static final int FLOATS_PER_VERTEX = 8;
    /** color(ARGB), packedOverlay, packedLight */
    private static final int INTS_PER_VERTEX = 3;
    private static final int INITIAL_VERTEX_CAPACITY = 64;
    private static final int DEFAULT_COLOR = 0xFFFFFFFF;
    /** OverlayTexture.NO_OVERLAY = pack(0, 10) */
    private static final int DEFAULT_OVERLAY = 0x000A0000;

    /** 同一次捕获的所有图层共享的顶点计数，保证跨图层的总预算有界。 */
    private final int[] sharedCount;
    private final int budgetLimit;
    private float[] floats;
    private int[] ints;
    private int vertexCount;
    /** 最近一次 {@link #addVertex} 的下标；{@code -1} 表示还没有顶点。 */
    private int current = -1;

    public PreviewBerVertexBuffer(int maxVertices) {
        this(new int[1], maxVertices);
    }

    PreviewBerVertexBuffer(int[] sharedCount, int maxVertices) {
        if (maxVertices < 0) throw new IllegalArgumentException("maxVertices < 0");
        this.sharedCount = sharedCount;
        this.budgetLimit = maxVertices;
        int initial = Math.min(INITIAL_VERTEX_CAPACITY, maxVertices);
        this.floats = new float[initial * FLOATS_PER_VERTEX];
        this.ints = new int[initial * INTS_PER_VERTEX];
    }

    /** 顶点写出预算：异常时由烘焙侧丢弃该格已收集的半成品，不影响已完成的格子。 */
    private void ensureWritable() {
        if (sharedCount[0] >= budgetLimit || vertexCount >= budgetLimit) {
            throw new IllegalStateException("preview BER vertex budget exceeded");
        }
        if (vertexCount < floats.length / FLOATS_PER_VERTEX) return;
        int oldCapacity = floats.length / FLOATS_PER_VERTEX;
        int newCapacity = Math.max(1, oldCapacity == 0 ? 1 : oldCapacity * 2);
        newCapacity = Math.min(newCapacity, budgetLimit);
        if (newCapacity <= oldCapacity) {
            throw new IllegalStateException("preview BER vertex budget exceeded");
        }
        floats = Arrays.copyOf(floats, newCapacity * FLOATS_PER_VERTEX);
        ints = Arrays.copyOf(ints, newCapacity * INTS_PER_VERTEX);
    }

    @Override
    public VertexConsumer addVertex(float x, float y, float z) {
        ensureWritable();
        sharedCount[0]++;
        int index = vertexCount++;
        current = index;
        int f = index * FLOATS_PER_VERTEX;
        floats[f] = x;
        floats[f + 1] = y;
        floats[f + 2] = z;
        floats[f + 3] = 0.0F;
        floats[f + 4] = 1.0F;
        floats[f + 5] = 0.0F;
        floats[f + 6] = 0.0F;
        floats[f + 7] = 0.0F;
        int i = index * INTS_PER_VERTEX;
        ints[i] = DEFAULT_COLOR;
        ints[i + 1] = DEFAULT_OVERLAY;
        ints[i + 2] = 0;
        return this;
    }

    @Override
    public VertexConsumer setColor(int red, int green, int blue, int alpha) {
        if (current >= 0) {
            ints[current * INTS_PER_VERTEX] = ((alpha & 0xFF) << 24) | ((red & 0xFF) << 16)
                    | ((green & 0xFF) << 8) | (blue & 0xFF);
        }
        return this;
    }

    @Override
    public VertexConsumer setUv(float u, float v) {
        if (current >= 0) {
            int f = current * FLOATS_PER_VERTEX;
            floats[f + 6] = u;
            floats[f + 7] = v;
        }
        return this;
    }

    @Override
    public VertexConsumer setUv1(int u, int v) {
        return setOverlay((u & 0xFFFF) | ((v & 0xFFFF) << 16));
    }

    @Override
    public VertexConsumer setOverlay(int packedOverlay) {
        if (current >= 0) ints[current * INTS_PER_VERTEX + 1] = packedOverlay;
        return this;
    }

    @Override
    public VertexConsumer setUv2(int u, int v) {
        return setLight((u & 0xFFFF) | ((v & 0xFFFF) << 16));
    }

    @Override
    public VertexConsumer setLight(int packedLight) {
        if (current >= 0) ints[current * INTS_PER_VERTEX + 2] = packedLight;
        return this;
    }

    @Override
    public VertexConsumer setNormal(float normalX, float normalY, float normalZ) {
        if (current >= 0) {
            int f = current * FLOATS_PER_VERTEX;
            floats[f + 3] = normalX;
            floats[f + 4] = normalY;
            floats[f + 5] = normalZ;
        }
        return this;
    }

    public int vertexCount() {
        return vertexCount;
    }

    public boolean isEmpty() {
        return vertexCount == 0;
    }

    /**
     * 把收集到的顶点按给定姿态与光照回放到目标缓冲区。
     *
     * @param pose       当前预览姿态（1/N 缩放 + 居中），顶点位置与法线都会经它变换
     * @param target     真正的 {@code RenderType} 缓冲区
     * @param packedLight 当前帧的光照；与顶点自带光照逐分量取 max
     */
    public void render(PoseStack.Pose pose, VertexConsumer target, int packedLight) {
        Matrix4f matrix = pose.pose();
        for (int index = 0; index < vertexCount; index++) {
            int f = index * FLOATS_PER_VERTEX;
            int i = index * INTS_PER_VERTEX;
            // addVertex 必须在 set* 之前：目标 BufferBuilder 是逐顶点累积的。
            target.addVertex(matrix, floats[f], floats[f + 1], floats[f + 2]);
            target.setColor(ints[i]);
            target.setUv(floats[f + 6], floats[f + 7]);
            target.setOverlay(ints[i + 1]);
            target.setLight(maxLight(ints[i + 2], packedLight));
            target.setNormal(pose, floats[f + 3], floats[f + 4], floats[f + 5]);
        }
    }

    /** 按 {@code LightTexture} 打包布局（低 16 位方块光、高 16 位天空光）逐分量取 max。 */
    static int maxLight(int vertexLight, int packedLight) {
        int block = Math.max(vertexLight & 0xFFFF, packedLight & 0xFFFF);
        int sky = Math.max((vertexLight >>> 16) & 0xFFFF, (packedLight >>> 16) & 0xFFFF);
        return block | (sky << 16);
    }
}
