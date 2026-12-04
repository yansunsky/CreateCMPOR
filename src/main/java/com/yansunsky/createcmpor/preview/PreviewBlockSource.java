package com.yansunsky.createcmpor.preview;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.Heightmap;

/** 只遍历已加载的非空区段。 / Reads only loaded, non-empty sections. */
final class PreviewBlockSource {
    /** 一次预览的区段索引上限。 / Bounds the section index for one capture (255³ needs at most 17³). */
    private static final int MAX_SECTIONS = 16_384;
    /** 上限按读过的压缩字和解码的格计数，不受服务器线程调度影响。
     *  Caps packed-word and voxel reads across both passes, independent of server scheduling. */
    private static final int MAX_DETAIL_READS = 2_500_000;

    private final int minSectionX, minSectionY, minSectionZ;
    private final int sectionsX, sectionsY;
    private final Section[] sections;
    private int detailReads;
    private boolean complete = true;

    PreviewBlockSource(ServerLevel level, BlockPos min, BlockPos maxExclusive) {
        minSectionX = min.getX() >> 4;
        minSectionY = Math.max(min.getY() >> 4, level.getMinSection());
        minSectionZ = min.getZ() >> 4;
        int maxSectionY = Math.min((maxExclusive.getY() - 1) >> 4, level.getMaxSection() - 1);
        sectionsX = ((maxExclusive.getX() - 1) >> 4) + 1 - minSectionX;
        sectionsY = Math.max(0, maxSectionY + 1 - minSectionY);
        int sectionsZ = ((maxExclusive.getZ() - 1) >> 4) + 1 - minSectionZ;
        long columns = (long) sectionsX * sectionsZ;
        if (columns > MAX_SECTIONS || columns * sectionsY > MAX_SECTIONS) {
            throw new ScanLimit("section footprint");
        }
        sections = new Section[(int) (columns * sectionsY)];
        if (sectionsY == 0) {
            return;
        }
        var cache = level.getChunkSource();
        for (int z = minSectionZ; z < minSectionZ + sectionsZ; z++) {
            for (int x = minSectionX; x < minSectionX + sectionsX; x++) {
                var chunk = cache.getChunkNow(x, z);
                if (chunk == null) {
                    complete = false;
                    continue;
                }
                // WORLD_SURFACE 已由 FULL 区块维护，表示每列最高非空气格的下一格。
                // Only reuse an existing heightmap. Priming one here would scan the entire chunk.
                var surface = chunk.hasPrimedHeightmap(Heightmap.Types.WORLD_SURFACE)
                        ? chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE) : null;
                for (int y = minSectionY; y <= maxSectionY; y++) {
                    var section = chunk.getSection(level.getSectionIndexFromSectionY(y));
                    if (section.hasOnlyAir() || !section.maybeHas(state -> !state.isAir())) {
                        continue;
                    }
                    BlockState first = section.getBlockState(0, 0, 0);
                    BlockState uniform = section.maybeHas(state -> state != first) ? null : first;
                    PackedStates rows = uniform == null ? PackedStates.of(section.getStates()) : null;
                    sections[index(x, y, z)] = new Section(section, uniform, surface, rows);
                }
            }
        }
    }

    boolean hasAllChunks() {
        return complete;
    }

    private int index(int x, int y, int z) {
        return (x - minSectionX) + sectionsX * ((y - minSectionY) + sectionsY * (z - minSectionZ));
    }

    BlockState stateAt(int x, int y, int z) {
        int sectionY = y >> 4;
        if (sectionY < minSectionY || sectionY >= minSectionY + sectionsY) {
            return null;
        }
        Section section = sections[index(x >> 4, sectionY, z >> 4)];
        return section == null ? null : section.blocks().getBlockState(x & 15, y & 15, z & 15);
    }

    /** 传递非空方块或同材质长方体，右上界不含。 / Visits non-air blocks or uniform boxes, max exclusive. */
    void visit(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, BoxVisitor visitor) {
        int firstY = Math.max(minY >> 4, minSectionY);
        int lastY = Math.min((maxY - 1) >> 4, minSectionY + sectionsY - 1);
        for (int sz = minZ >> 4; sz <= (maxZ - 1) >> 4; sz++) {
            int z0 = Math.max(minZ, sz << 4), z1 = Math.min(maxZ, (sz + 1) << 4);
            for (int sy = firstY; sy <= lastY; sy++) {
                int y0 = Math.max(minY, sy << 4), y1 = Math.min(maxY, (sy + 1) << 4);
                for (int sx = minX >> 4; sx <= (maxX - 1) >> 4; sx++) {
                    Section section = sections[index(sx, sy, sz)];
                    if (section == null) {
                        continue;
                    }
                    int x0 = Math.max(minX, sx << 4), x1 = Math.min(maxX, (sx + 1) << 4);
                    if (section.uniform() != null) {
                        visitor.accept(section.uniform(), x0, y0, z0, x1, y1, z1);
                        continue;
                    }
                    if (section.rows() != null) {
                        visitPackedStates(section.rows(), x0, y0, z0, x1, y1, z1, visitor);
                    } else {
                        visitMixed(section, x0, y0, z0, x1, y1, z1, visitor);
                    }
                    checkBudget();
                }
            }
        }
    }

    private void visitPackedStates(PackedStates states, int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                                   BoxVisitor visitor) {
        int xBase = minX & ~15;
        int x0 = minX - xBase;
        int x1 = maxX - xBase;
        int bits = states.bits();
        int entries = states.entriesPerWord();
        for (int y = minY; y < maxY; y++) {
            for (int z = minZ; z < maxZ; z++) {
                int row = ((y & 15) << 8) | ((z & 15) << 4);
                int from = row + x0;
                int to = row + x1;
                int wordBase = from / entries * entries;
                for (int word = from / entries; wordBase < to; word++, wordBase += entries) {
                    int firstBit = Math.max(0, from - wordBase) * bits;
                    int endBit = Math.min(entries, to - wordBase) * bits;
                    long data = states.data()[word];
                    // 先裁剪外壁和字的填充位。 / Clip exterior walls and word padding before decoding.
                    long mask = (-1L << firstBit) & (-1L >>> (64 - endBit));
                    long remaining = (data ^ states.airWord()) & mask;
                    detailReads++;
                    while (remaining != 0L) {
                        int slot = Long.numberOfTrailingZeros(remaining) / bits;
                        int shift = slot * bits;
                        remaining &= ~(states.idMask() << shift);
                        detailReads++;
                        BlockState state = states.palette().valueFor((int) ((data >>> shift) & states.idMask()));
                        if (!state.isAir()) {
                            int x = xBase + wordBase + slot - row;
                            visitor.accept(state, x, y, z, x + 1, y + 1, z + 1);
                        }
                    }
                }
            }
        }
    }

    private void visitMixed(Section section, int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                            BoxVisitor visitor) {
        LevelChunkSection blocks = section.blocks();
        Heightmap surface = section.surface();
        for (int z = minZ; z < maxZ; z++) {
            for (int x = minX; x < maxX; x++) {
                int localX = x & 15;
                int localZ = z & 15;
                int top = surface == null ? maxY : Math.min(maxY, surface.getFirstAvailable(localX, localZ));
                if (top <= minY) {
                    continue;
                }
                detailReads += top - minY;
                for (int y = minY; y < top; y++) {
                    BlockState state = blocks.getBlockState(localX, y & 15, localZ);
                    if (!state.isAir()) {
                        visitor.accept(state, x, y, z, x + 1, y + 1, z + 1);
                    }
                }
            }
        }
    }

    private void checkBudget() {
        if (detailReads > MAX_DETAIL_READS) {
            throw new ScanLimit("detail reads");
        }
    }

    private record Section(LevelChunkSection blocks, BlockState uniform, Heightmap surface, PackedStates rows) {
    }

    /** 每个字存固定数量的索引，索引不跨字。 / Palette indices never straddle packed words. */
    private record PackedStates(long[] data, Palette<BlockState> palette, int bits, int entriesPerWord,
                                long idMask, long airWord) {
        static PackedStates of(PalettedContainer<BlockState> states) {
            var data = states.data;
            if (!(data.storage() instanceof SimpleBitStorage storage)) {
                return null;
            }
            int bits = storage.getBits();
            // 4–8 位是区段本地调色板，更宽则使用全局表并保留原有逐格路径。
            // The 4–8-bit local palettes are cheap to inspect; retain the fallback for global palettes.
            if (bits < 4 || bits > 8 || storage.getSize() != 16 * 16 * 16) {
                return null;
            }
            var palette = data.palette();
            for (int id = 0; id < palette.getSize(); id++) {
                if (palette.valueFor(id).isAir()) {
                    int entries = Long.SIZE / bits;
                    long airWord = 0L;
                    for (int slot = 0; slot < entries; slot++) {
                        airWord |= (long) id << (slot * bits);
                    }
                    return new PackedStates(storage.getRaw(), palette, bits, entries, (1L << bits) - 1, airWord);
                }
            }
            return null;
        }
    }

    @FunctionalInterface
    interface BoxVisitor {
        void accept(BlockState state, int minX, int minY, int minZ, int maxX, int maxY, int maxZ);
    }

    static final class ScanLimit extends RuntimeException {
        ScanLimit(String reason) {
            super(reason, null, false, false);
        }
    }
}
