package com.yansunsky.createcmpor.client.preview;

import com.yansunsky.createcmpor.preview.PreviewSnapshot;

/** Compatibility helper for callers that need a compact static preview. */
public final class PreviewThumbnail {
    private PreviewThumbnail() {}

    public static PreviewSnapshot from(PreviewSnapshot source) {
        return from(source, 8 * 8 * 8);
    }

    /** @param volumeLimit maximum total cells, not a per-axis edge */
    public static PreviewSnapshot from(PreviewSnapshot source, int volumeLimit) {
        var sampling = com.yansunsky.createcmpor.preview.PreviewDetail.prepare(source, volumeLimit);
        while (!sampling.advance(4096)) {
            // Compatibility call sites are limited to already bounded thumbnail work.
        }
        return sampling.result();
    }
}
