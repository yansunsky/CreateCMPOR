package com.yansunsky.createcmpor.preview;

import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

@GameTestHolder("createcmpor")
@PrefixGameTestTemplate(false)
public final class PreviewCaptureGameTests {
    /** 空白游戏测试结构。 / Empty GameTest structure. */
    private static final String TEMPLATE = "io_fixture";
    /** 预览采集回归批次。 / Preview capture regression batch. */
    private static final String BATCH = "preview_capture";

    private PreviewCaptureGameTests() {
    }

    @GameTest(template = TEMPLATE, batch = BATCH)
    public static void small_rooms_keep_full_resolution_and_snapshot_format(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        for (int size : new int[]{7, 15, 31, 45, 63}) {
            BlockPos min = new BlockPos(size * 96 + 13, 1, -1401);
            BlockPos first = min.offset(1, 2, 1);
            level.setBlockAndUpdate(first, Blocks.COPPER_BLOCK.defaultBlockState());
            level.setBlockAndUpdate(first.offset(2, 1, 1), Blocks.LAPIS_BLOCK.defaultBlockState());
            // An adjacent wall in the same section is outside the preview bounds.
            level.setBlockAndUpdate(min.offset(1, 2, -1), Blocks.BEDROCK.defaultBlockState());
            PreviewSnapshot snapshot = PreviewCapture.capture(level, bounds(min, min.offset(size, size, size)), 8192);
            helper.assertTrue(snapshot != null, "room size " + size + " lost its preview");
            helper.assertValueEqual(snapshot.width(), 3, "crop width");
            helper.assertValueEqual(snapshot.height(), 2, "crop height");
            helper.assertValueEqual(snapshot.depth(), 2, "crop depth");
            helper.assertValueEqual(snapshot.nonAirCount(), 2, "occupied blocks within the crop");
            assertBlock(helper, snapshot, 0, 0, 0, Blocks.COPPER_BLOCK);
            assertBlock(helper, snapshot, 2, 1, 1, Blocks.LAPIS_BLOCK);
            assertRoundTrip(helper, snapshot);
        }
        helper.succeed();
    }

    @GameTest(template = TEMPLATE, batch = BATCH)
    public static void preview_127_preserves_an_off_grid_block_and_tall_structure(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos min = new BlockPos(-4109, 5, -4097);
        BlockPos base = min.offset(2, 1, 3);
        BlockPos top = base.above(64);
        level.setBlockAndUpdate(base, Blocks.COPPER_BLOCK.defaultBlockState());
        level.setBlockAndUpdate(top, Blocks.REDSTONE_BLOCK.defaultBlockState());
        // Both samples lie away from the room origin and in different vertical sections.
        PreviewSnapshot snapshot = PreviewCapture.capture(level, bounds(min, min.offset(127, 127, 127)), 8192);
        helper.assertTrue(snapshot != null, "127 cubed room has no preview");
        helper.assertValueEqual(snapshot.width(), 1, "tall structure crop width");
        helper.assertValueEqual(snapshot.height(), 65, "tall structure crop height");
        helper.assertValueEqual(snapshot.nonAirCount(), 2, "both isolated blocks are captured");
        assertBlock(helper, snapshot, 0, 0, 0, Blocks.COPPER_BLOCK);
        assertBlock(helper, snapshot, 0, 64, 0, Blocks.REDSTONE_BLOCK);
        assertRoundTrip(helper, snapshot);
        helper.succeed();
    }

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 100)
    public static void preview_255_downsamples_both_corners_without_loading_empty_chunks(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos min = new BlockPos(-8209, 9, 8190);
        BlockPos end = min.offset(254, 254, 254);
        BlockPos gap = min.offset(128, 20, 128);
        level.setBlockAndUpdate(min, Blocks.COPPER_BLOCK.defaultBlockState());
        level.setBlockAndUpdate(end, Blocks.LAPIS_BLOCK.defaultBlockState());
        helper.assertTrue(!level.hasChunk(gap.getX() >> 4, gap.getZ() >> 4), "fixture middle must begin unloaded");
        PreviewSnapshot snapshot = PreviewCapture.capture(level, bounds(min, end.offset(1, 1, 1)), 64);
        helper.assertTrue(snapshot != null, "255 cubed room has no preview");
        helper.assertTrue(snapshot.volume() <= 64, "downsampled volume exceeds the configured cap");
        helper.assertValueEqual(snapshot.nonAirCount(), 2, "air must not outvote either isolated block");
        assertBlock(helper, snapshot, 0, 0, 0, Blocks.COPPER_BLOCK);
        assertBlock(helper, snapshot, snapshot.width() - 1, snapshot.height() - 1,
                snapshot.depth() - 1, Blocks.LAPIS_BLOCK);
        helper.assertTrue(!level.hasChunk(gap.getX() >> 4, gap.getZ() >> 4), "capture must not load missing chunks");
        assertRoundTrip(helper, snapshot);
        helper.succeed();
    }

    @GameTest(template = TEMPLATE, batch = BATCH)
    public static void preview_exact_clips_uniform_sections_and_keeps_both_states(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        var chunk = level.getChunk(368, 368);
        var uniform = Blocks.POLISHED_ANDESITE.defaultBlockState();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        int origin = 368 * 16;
        for (int y = 16; y < 32; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    chunk.setBlockState(cursor.set(origin + x, y, origin + z), uniform, false);
                }
            }
        }
        // The crop crosses a section boundary, with two different states and a one-cell opening.
        BlockPos min = new BlockPos(368 * 16 + 15, 20, 368 * 16 + 3);
        var log = Blocks.OAK_LOG.defaultBlockState().setValue(
                net.minecraft.world.level.block.RotatedPillarBlock.AXIS, net.minecraft.core.Direction.Axis.Z);
        level.setBlockAndUpdate(min.offset(1, 0, 0), log);
        level.setBlockAndUpdate(min.offset(1, 0, 2), Blocks.COPPER_BLOCK.defaultBlockState());
        PreviewSnapshot snapshot = PreviewCapture.capture(level, bounds(min, min.offset(2, 2, 3)), 1);
        helper.assertTrue(snapshot != null && snapshot.isExact(), "clipped uniform section lost exact preview");
        helper.assertValueEqual(snapshot.nonAirCount(), 8, "the cropped plane and two adjoining blocks");
        PreviewSnapshot loaded = PreviewSnapshot.load(snapshot.save());
        helper.assertTrue(loaded != null && loaded.isExact(), "exact grid did not survive save/load");
        helper.assertTrue(loaded.stateAt(loaded.cellIndex(1, 0, 0)) == log, "axis property lost in round trip");
        helper.assertTrue(loaded.stateAt(loaded.cellIndex(1, 0, 1)) == null, "single air gap filled in");
        assertBlock(helper, loaded, 0, 0, 0, Blocks.POLISHED_ANDESITE);
        assertBlock(helper, loaded, 1, 0, 2, Blocks.COPPER_BLOCK);
        assertRoundTrip(helper, snapshot);
        var invalid = snapshot.save();
        invalid.putByteArray("sparseCells", new byte[]{0, 1});
        helper.assertTrue(PreviewSnapshot.load(invalid) == null, "malformed sparse payload accepted");
        helper.succeed();
    }

    @GameTest(template = TEMPLATE, batch = BATCH)
    public static void preview_255_clips_the_closed_shell_without_exhausting_its_budget(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos min = new BlockPos(-12287, 17, 12289);
        BlockPos max = min.offset(255, 255, 255);
        // Full roof raises WORLD_SURFACE even in empty columns. X/Z faces cut through edge sections.
        var wall = Blocks.BEDROCK.defaultBlockState();
        for (int z = min.getZ() - 1; z <= max.getZ(); z++) {
            for (int x = min.getX() - 1; x <= max.getX(); x++) {
                level.setBlock(new BlockPos(x, min.getY() - 1, z), wall, Block.UPDATE_KNOWN_SHAPE);
                level.setBlock(new BlockPos(x, max.getY(), z), wall, Block.UPDATE_KNOWN_SHAPE);
            }
        }
        for (int y = min.getY(); y < max.getY(); y++) {
            for (int offset = 0; offset < 255; offset++) {
                int x = min.getX() + offset;
                int z = min.getZ() + offset;
                level.setBlock(new BlockPos(x, y, min.getZ() - 1), wall, Block.UPDATE_KNOWN_SHAPE);
                level.setBlock(new BlockPos(x, y, max.getZ()), wall, Block.UPDATE_KNOWN_SHAPE);
                level.setBlock(new BlockPos(min.getX() - 1, y, z), wall, Block.UPDATE_KNOWN_SHAPE);
                level.setBlock(new BlockPos(max.getX(), y, z), wall, Block.UPDATE_KNOWN_SHAPE);
            }
        }
        // Keep an interior block even when it shares the shell state and its packed row.
        level.setBlockAndUpdate(min, wall);
        level.setBlockAndUpdate(min.offset(1, 19, 1), Blocks.GOLD_BLOCK.defaultBlockState());
        PreviewSnapshot snapshot = PreviewCapture.capture(level, bounds(min, max), 8192);
        helper.assertTrue(snapshot != null, "closed 255 cubed shell consumed the preview budget");
        helper.assertValueEqual(snapshot.width(), 2, "shell was excluded from crop width");
        helper.assertValueEqual(snapshot.height(), 20, "shell was excluded from crop height");
        helper.assertValueEqual(snapshot.depth(), 2, "shell was excluded from crop depth");
        helper.assertValueEqual(snapshot.nonAirCount(), 2, "only the two interior blocks belong to the preview");
        assertBlock(helper, snapshot, 0, 0, 0, Blocks.BEDROCK);
        assertBlock(helper, snapshot, 1, 19, 1, Blocks.GOLD_BLOCK);
        assertRoundTrip(helper, snapshot);
        helper.succeed();
    }

    @GameTest(template = TEMPLATE, batch = BATCH)
    public static void dense_room_over_exact_budget_retains_sampled_preview(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos min = new BlockPos(12800, 16, -12800);
        BlockPos max = min.offset(80, 64, 64);
        var stone = Blocks.STONE.defaultBlockState();
        var pos = new BlockPos.MutableBlockPos();
        for (int z = min.getZ(); z < max.getZ(); z += 16) {
            for (int x = min.getX(); x < max.getX(); x += 16) {
                var chunk = level.getChunk(x >> 4, z >> 4);
                for (int bx = x; bx < x + 16; bx++) {
                    for (int bz = z; bz < z + 16; bz++) {
                        for (int y = min.getY(); y < max.getY(); y++) {
                            chunk.setBlockState(pos.set(bx, y, bz), stone, false);
                        }
                    }
                }
            }
        }
        PreviewSnapshot snapshot = PreviewCapture.capture(level, bounds(min, max), 8192);
        helper.assertTrue(snapshot != null && !snapshot.isExact(), "over-budget room lost the sampled preview");
        helper.assertValueEqual(snapshot.width(), 20, "sampling step 4 along 80-block edge");
        helper.assertValueEqual(snapshot.volume(), 5120, "budgeted sampled grid size");
        helper.assertValueEqual(snapshot.nonAirCount(), 5120, "full sampled grid remains occupied");
        assertBlock(helper, snapshot, 0, 0, 0, Blocks.STONE);
        assertRoundTrip(helper, snapshot);
        helper.succeed();
    }

    private static AABB bounds(BlockPos min, BlockPos maxExclusive) {
        return new AABB(min.getX(), min.getY(), min.getZ(),
                maxExclusive.getX(), maxExclusive.getY(), maxExclusive.getZ());
    }

    private static void assertRoundTrip(GameTestHelper helper, PreviewSnapshot snapshot) {
        PreviewSnapshot restored = PreviewSnapshot.load(snapshot.save());
        helper.assertTrue(restored != null, "existing snapshot codec rejected the captured data");
        helper.assertValueEqual(restored.save(), snapshot.save(), "snapshot codec round trip");
    }

    private static void assertBlock(GameTestHelper helper, PreviewSnapshot snapshot, int x, int y, int z, Block block) {
        var state = snapshot.stateAt(snapshot.cellIndex(x, y, z));
        helper.assertTrue(state != null && state.is(block), "missing expected block " + block + " at " + x + "," + y + "," + z);
    }
}
