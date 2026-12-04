package com.yansunsky.createcmpor.preview;

import net.minecraft.core.BlockPos;

/** Display-only fidelity tiers. The full-resolution source remains the persistent snapshot. */
public enum PreviewDetail {
    BLUR(8 * 8 * 8), LOW(16 * 16 * 16), MEDIUM(32 * 32 * 32), HIGH(45 * 45 * 45), FULL(Integer.MAX_VALUE);

    private static final PreviewDetail[] TIERS = values();
    private final int volumeLimit;

    PreviewDetail(int volumeLimit) {
        this.volumeLimit = volumeLimit;
    }

    public int volumeLimit() { return volumeLimit; }
    public PreviewDetail higher() { return TIERS[Math.min(ordinal() + 1, FULL.ordinal())]; }
    public PreviewDetail lower() { return TIERS[Math.max(ordinal() - 1, BLUR.ordinal())]; }

    /** Returns the cheapest tier that can display this source without downsampling. */
    public static PreviewDetail nativeDetail(PreviewSnapshot source) {
        for (PreviewDetail tier : TIERS) if (source.volume() <= tier.volumeLimit) return tier;
        return FULL;
    }

    public Sampling prepare(PreviewSnapshot source) { return new Sampling(source, volumeLimit); }

    public static Sampling prepare(PreviewSnapshot source, int volumeLimit) {
        if (volumeLimit < 1) throw new IllegalArgumentException("volumeLimit must be positive");
        return new Sampling(source, volumeLimit);
    }

    /** Client-side resumable derivation; the source snapshot is never modified or serialized. */
    public static final class Sampling {
        private final PreviewSnapshot source;
        private final int width, height, depth;
        private final short[] cells;
        private int cursor, occupied;
        private PreviewSnapshot result;

        private Sampling(PreviewSnapshot source, int volumeLimit) {
            this.source = source;
            if (source.volume() <= volumeLimit) {
                width = source.width();
                height = source.height();
                depth = source.depth();
                cells = null;
                result = source;
                return;
            }
            double low = 0, high = 1;
            for (int i = 0; i < 40; i++) {
                double scale = (low + high) * 0.5;
                long volume = (long) scaled(source.width(), scale) * scaled(source.height(), scale)
                        * scaled(source.depth(), scale);
                if (volume <= volumeLimit) low = scale;
                else high = scale;
            }
            width = scaled(source.width(), low);
            height = scaled(source.height(), low);
            depth = scaled(source.depth(), low);
            cells = new short[width * height * depth];
        }

        private static int scaled(int size, double scale) { return Math.max(1, (int) (size * scale)); }

        public boolean advance(int cellBudget) {
            if (result != null) return true;
            int count = source.storedCellCount();
            int end = cursor + Math.min(Math.max(1, cellBudget), count - cursor);
            int sw = source.width(), sh = source.height();
            for (; cursor < end; cursor++) {
                int state = source.storedPaletteIndex(cursor);
                if (state == 0) continue;
                int linear = source.storedCellIndex(cursor);
                int x = bucket(linear % sw, sw, width);
                int y = bucket(linear / sw % sh, sh, height);
                int z = bucket(linear / (sw * sh), source.depth(), depth);
                int target = x + width * (y + height * z);
                if (cells[target] == 0) { cells[target] = (short) state; occupied++; }
            }
            if (cursor < count) return false;
            int[] positions = new int[occupied];
            short[] states = new short[occupied];
            for (int i = 0, out = 0; i < cells.length; i++) {
                if (cells[i] == 0) continue;
                positions[out] = i;
                states[out++] = cells[i];
            }
            result = PreviewSnapshot.exact(width, height, depth, BlockPos.ZERO, source.palette(),
                    positions, states, null, null, null, 0, null);
            return true;
        }

        private static int bucket(int cell, int sourceSize, int targetSize) {
            return (int) (((2L * cell + 1) * targetSize) / (2L * sourceSize));
        }

        public PreviewSnapshot result() { return result; }
    }
}
