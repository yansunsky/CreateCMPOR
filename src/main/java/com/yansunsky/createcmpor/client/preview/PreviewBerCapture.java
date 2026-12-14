package com.yansunsky.createcmpor.client.preview;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 烘焙期给 {@code BlockEntityRenderDispatcher#renderItem} 用的离屏 {@link MultiBufferSource}。
 *
 * <p>每个 {@code RenderType} 一个 {@link PreviewBerVertexBuffer}，并保持首次请求顺序（与 BER 自己的绘制顺序一致）。
 * 每格使用独立的一次捕获；渲染器中途抛异常时整格丢弃，已完成的格子不受影响。
 */
public final class PreviewBerCapture implements MultiBufferSource {
    private final int[] used = new int[1];
    private final int maxVertices;
    private final Map<RenderType, PreviewBerVertexBuffer> layers = new LinkedHashMap<>();

    public PreviewBerCapture(int maxVertices) {
        if (maxVertices < 0) throw new IllegalArgumentException("maxVertices < 0");
        this.maxVertices = maxVertices;
    }

    @Override
    public VertexConsumer getBuffer(RenderType renderType) {
        return layers.computeIfAbsent(renderType, type -> new PreviewBerVertexBuffer(used, maxVertices));
    }

    /** 本次捕获（所有图层合计）写出的顶点数。 */
    public int vertexCount() {
        return used[0];
    }

    /** 结束本次捕获，丢弃空图层并返回剩余图层；之后此对象不再使用。 */
    public List<PreviewBerLayer> finish() {
        if (layers.isEmpty()) return List.of();
        List<PreviewBerLayer> result = new ArrayList<>(layers.size());
        for (Map.Entry<RenderType, PreviewBerVertexBuffer> entry : layers.entrySet()) {
            if (!entry.getValue().isEmpty()) result.add(new PreviewBerLayer(entry.getKey(), entry.getValue()));
        }
        layers.clear();
        return List.copyOf(result);
    }
}
