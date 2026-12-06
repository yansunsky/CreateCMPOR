package com.yansunsky.createcmpor.evaluation;

import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.processing.burner.BlazeBurnerBlock;
import com.simibubi.create.content.processing.burner.BlazeBurnerBlock.HeatLevel;
import com.yansunsky.createcmpor.Config;
import com.yansunsky.createcmpor.init.ModItems;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction.Axis;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.nio.file.Files;
import java.util.Map;
import java.util.UUID;

@GameTestHolder("createcmpor")
@PrefixGameTestTemplate(false)
public final class FactoryFollowUpGameTests {
    private FactoryFollowUpGameTests() {
    }

    @GameTest(template = "io_fixture", batch = "factory_follow_up_census")
    public static void census_offsets_only_equivalent_block_states(GameTestHelper helper) {
        var level = helper.getLevel();
        var first = helper.absolutePos(new BlockPos(1, 2, 1));
        var second = first.east();
        var third = first.east(2);
        var fourth = first.east(3);
        var bounds = new AABB(Vec3.atLowerCornerOf(first), Vec3.atLowerCornerOf(fourth.offset(1, 1, 1)));
        var logs = Blocks.OAK_LOG.defaultBlockState();
        var sideways = logs.setValue(RotatedPillarBlock.AXIS, Axis.X);
        var burner = AllBlocks.BLAZE_BURNER.getDefaultState();
        var sleeping = burner.setValue(BlazeBurnerBlock.HEAT_LEVEL, HeatLevel.SMOULDERING);
        var heated = burner.setValue(BlazeBurnerBlock.HEAT_LEVEL, HeatLevel.KINDLED);
        level.setBlockAndUpdate(first, logs);
        level.setBlockAndUpdate(second, sideways);
        level.setBlockAndUpdate(third, sideways);
        level.setBlockAndUpdate(fourth, sleeping);

        var before = BlockCensus.capture(level, bounds);
        level.setBlockAndUpdate(first, logs.setValue(RotatedPillarBlock.AXIS, Axis.Z));
        level.setBlockAndUpdate(third, Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(fourth, heated);
        helper.assertValueEqual(BlockCensus.vanishedAsItems(level, before, BlockCensus.capture(level, bounds),
                level.registryAccess()), Map.of(item("oak_log"), 1L), "one log was removed and the other changes preserve yield");

        var slab = Blocks.STONE_SLAB.defaultBlockState();
        level.setBlockAndUpdate(first, slab.setValue(SlabBlock.TYPE, SlabType.DOUBLE));
        before = BlockCensus.capture(level, bounds);
        level.setBlockAndUpdate(first, slab);
        helper.assertValueEqual(BlockCensus.vanishedAsItems(level, before, BlockCensus.capture(level, bounds),
                level.registryAccess()), Map.of(item("stone_slab"), 2L), "double and single slabs have different drops");
        helper.succeed();
    }

    @GameTest(template = "io_fixture", batch = "factory_follow_up_blacklist")
    public static void ban_commands_persist_existing_blacklist(GameTestHelper helper) throws Exception {
        var level = helper.getLevel();
        var server = level.getServer();
        var dispatcher = server.getCommands().getDispatcher();
        var player = new FakePlayer(level, new GameProfile(UUID.randomUUID(), "ccmpor_ban_test"));
        var permitted = player.createCommandSourceStack().withPermission(2);
        var config = FMLPaths.CONFIGDIR.get().resolve("createcmpor-common.toml");
        var items = Config.SUSPICIOUS_ITEMS.get();
        var blocks = Config.SUSPICIOUS_BLOCKS.get();
        var mods = Config.SUSPICIOUS_MODS.get();
        try {
            helper.assertValueEqual(dispatcher.execute("ccmpor ban", permitted), 0, "empty hand");
            expectSyntaxFailure(helper, () -> dispatcher.execute("ccmpor banmod", server.createCommandSourceStack()));
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WHEAT_SEEDS));
            expectSyntaxFailure(helper, () -> dispatcher.execute("ccmpor ban", permitted.withPermission(0)));
            helper.assertValueEqual(dispatcher.execute("ccmpor ban", permitted), 1, "ban added a block item");
            helper.assertValueEqual(dispatcher.execute("ccmpor ban", permitted), 0, "duplicate ban");
            helper.assertTrue(Config.SUSPICIOUS_ITEMS.get().containsAll(items), "old item bans preserved");
            helper.assertTrue(Config.SUSPICIOUS_BLOCKS.get().containsAll(blocks), "old block bans preserved");
            expectBan(helper, () -> Blacklist.checkItem(ResourceLocation.withDefaultNamespace("wheat_seeds")),
                    "message.createcmpor.evaluation.item_blacklisted");
            expectBan(helper, () -> Blacklist.checkBlock(ResourceLocation.withDefaultNamespace("wheat")),
                    "message.createcmpor.evaluation.block_blacklisted");

            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(ModItems.LAUNCHER_STICK.get()));
            helper.assertValueEqual(dispatcher.execute("ccmpor banmod", permitted), 1, "banmod added the held item's namespace");
            helper.assertValueEqual(dispatcher.execute("ccmpor banmod", permitted), 0, "duplicate banmod");
            helper.assertTrue(Config.SUSPICIOUS_MODS.get().containsAll(mods), "old mod bans preserved");
            expectBan(helper, () -> Blacklist.checkItem(ResourceLocation.fromNamespaceAndPath("createcmpor", "launcher_stick")),
                    "message.createcmpor.evaluation.item_mod_blacklisted");
            var saved = Files.readString(config);
            helper.assertTrue(saved.contains("minecraft:wheat_seeds") && saved.contains("minecraft:wheat")
                    && saved.matches("(?s).*suspiciousMods\\s*=\\s*\\[[^]]*\"createcmpor\"[^]]*].*"),
                    "all three lists were written to COMMON TOML");
        } finally {
            Config.SUSPICIOUS_ITEMS.set(items);
            Config.SUSPICIOUS_BLOCKS.set(blocks);
            Config.SUSPICIOUS_MODS.set(mods);
            Config.SPEC.save();
        }
        helper.succeed();
    }

    private static EvaluationTrace.FlowKey item(String path) {
        ResourceLocation id = ResourceLocation.withDefaultNamespace(path);
        return EvaluationTrace.FlowKey.item(id, id.toString());
    }

    private static void expectSyntaxFailure(GameTestHelper helper, CommandCall call) {
        try {
            call.run();
            helper.fail("the command should reject this source");
        } catch (CommandSyntaxException expected) {
            // Expected permission or player-only failure.
        }
    }

    private static void expectBan(GameTestHelper helper, Runnable check, String reason) {
        try {
            check.run();
            helper.fail("expected " + reason);
        } catch (EvaluationStorageBridge.UnsupportedContentException rejected) {
            helper.assertValueEqual(rejected.getMessage(), reason, "blacklist rejection reason");
        }
    }

    @FunctionalInterface
    private interface CommandCall {
        void run() throws CommandSyntaxException;
    }
}
