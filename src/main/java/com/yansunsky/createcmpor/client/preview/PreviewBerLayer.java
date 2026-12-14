package com.yansunsky.createcmpor.client.preview;

import net.minecraft.client.renderer.RenderType;

/** 方块实体渲染器在烘焙期写出的一个 {@link RenderType} 图层。 */
public final class PreviewBerLayer {
    private final RenderType renderType;
    private final PreviewBerVertexBuffer vertices;

    PreviewBerLayer(RenderType renderType, PreviewBerVertexBuffer vertices) {
        this.renderType = renderType;
        this.vertices = vertices;
    }

    public RenderType renderType() {
        return renderType;
    }

    public PreviewBerVertexBuffer vertices() {
        return vertices;
    }
}
