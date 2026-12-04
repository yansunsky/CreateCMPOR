package com.yansunsky.createcmpor.evaluation;

import com.mojang.authlib.GameProfile;
import com.yansunsky.createcmpor.block.EvaluatorBlockEntity;
import com.yansunsky.createcmpor.block.FactoryBlockEntity;
import com.yansunsky.createcmpor.block.ParallelInputBlockEntity;
import com.yansunsky.createcmpor.init.ModBlocks;
import com.yansunsky.createcmpor.init.ModItems;
import com.yansunsky.createcmpor.stress.FactoryStressAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.GameTestServer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@GameTestHolder("createcmpor")
@PrefixGameTestTemplate(false)
public final class PortlessSolidificationGameTests {
    private static final String TEMPLATE = "io_fixture";
    private static final BlockPos MACHINE = new BlockPos(1, 2, 1);

    private PortlessSolidificationGameTests() { }

    @GameTest(template = TEMPLATE, batch = "portless_solidification", timeoutTicks = 250)
    public static void portless_normal_launcher_solidifies_immediately(GameTestHelper helper) throws Exception {
        assertPortlessSolidification(helper, ModItems.LAUNCHER_STICK.get());
    }

    @GameTest(template = TEMPLATE, batch = "portless_solidification", timeoutTicks = 250)
    public static void portless_purification_launcher_solidifies_immediately(GameTestHelper helper) throws Exception {
        assertPortlessSolidification(helper, ModItems.PURIFICATION_STICK.get());
    }

    @GameTest(template = TEMPLATE, batch = "portless_solidification", timeoutTicks = 250)
    public static void unconfigured_input_still_evaluates(GameTestHelper helper) throws Exception {
        assertPortStartsEvaluation(helper, ModBlocks.INPUT.get(), false);
    }

    @GameTest(template = TEMPLATE, batch = "portless_solidification", timeoutTicks = 250)
    public static void unconfigured_parallel_input_still_evaluates(GameTestHelper helper) throws Exception {
        assertPortStartsEvaluation(helper, ModBlocks.PARALLEL_INPUT.get(), false);
    }

    @GameTest(template = TEMPLATE, batch = "portless_solidification", timeoutTicks = 250)
    public static void unconfigured_output_still_evaluates(GameTestHelper helper) throws Exception {
        assertPortStartsEvaluation(helper, ModBlocks.OUTPUT.get(), false);
    }

    @GameTest(template = TEMPLATE, batch = "portless_solidification", timeoutTicks = 250)
    public static void unconfigured_stress_input_still_evaluates(GameTestHelper helper) throws Exception {
        assertPortStartsEvaluation(helper, ModBlocks.STRESS_INPUT.get(), false);
    }

    @GameTest(template = TEMPLATE, batch = "portless_solidification", timeoutTicks = 250)
    public static void unconfigured_stress_output_still_evaluates(GameTestHelper helper) throws Exception {
        assertPortStartsEvaluation(helper, ModBlocks.STRESS_OUTPUT.get(), false);
    }

    @GameTest(template = TEMPLATE, batch = "portless_solidification", timeoutTicks = 250)
    public static void far_parallel_input_preserves_branch_count(GameTestHelper helper) throws Exception {
        assertPortStartsEvaluation(helper, ModBlocks.PARALLEL_INPUT.get(), true);
    }

    private static void assertPortlessSolidification(GameTestHelper helper, Item launcher) throws Exception {
        var fixture = fixture(helper, 3);
        var room = fixture.room();
        var level = helper.getLevel();
        var server = level.getServer();
        var pos = helper.absolutePos(MACHINE);
        var machineKey = GlobalPos.of(level.dimension(), pos);
        var originalState = level.getBlockState(pos);
        var originalNbt = level.getBlockEntity(pos).saveWithFullMetadata(level.registryAccess());
        room.level().setBlockAndUpdate(room.inside(), Blocks.CHEST.defaultBlockState());
        var chest = (ChestBlockEntity) room.level().getBlockEntity(room.inside());
        chest.setItem(4, new ItemStack(Items.DIAMOND, 7));
        var originalChest = chest.saveWithFullMetadata(room.level().registryAccess());
        var originalForced = evaluationForcedChunks(server);
        helper.assertTrue(!originalForced.isEmpty(), "the test preset must load an evaluation level");
        var originalStaging = stagingEntries(server);

        try {
            helper.assertValueEqual(click(level, pos, fixture.player(), launcher), ItemInteractionResult.CONSUME,
                    "the bound machine consumed the launcher click");
            helper.assertBlockPresent(ModBlocks.FACTORY.get(), MACHINE);
            var blockEntity = level.getBlockEntity(pos);
            helper.assertTrue(blockEntity instanceof FactoryBlockEntity, "expected an immediate factory, not an evaluator");
            var factory = (FactoryBlockEntity) blockEntity;
            helper.assertValueEqual(factory.getRoomCode(), room.code(), "factory room ID");
            helper.assertTrue(factory.isInstalled() && factory.hasRestoreData(), "installed factory must retain restore data");
            helper.assertValueEqual(factory.getFactoryCount(), 1, "portless factory count");
            helper.assertValueEqual(factory.getItemHandler().getSlots(), 0, "inert factory item slots");
            helper.assertValueEqual(factory.getFluidHandler().getTanks(), 0, "inert factory fluid tanks");
            helper.assertValueEqual(factory.getEnergyHandler().getMaxEnergyStored(), 0, "inert factory energy capacity");
            var stress = FactoryStressAccess.get(factory);
            helper.assertTrue(!stress.isConsume() && !stress.isProvide() && factory.getGeneratedSpeed() == 0,
                    "inert factory must not consume or provide stress");
            helper.assertValueEqual(FactoryIndexSavedData.get(server).snapshotAll().getOrDefault(room.code(), List.of()),
                    List.of(machineKey), "portless factory index");
            var manager = EvaluationManager.INSTANCE;
            helper.assertTrue(!manager.isRoomLocked(server, room.code()) && !manager.isMachineLocked(server, machineKey),
                    "portless solidification must not leave an evaluation session");
            helper.assertValueEqual(evaluationForcedChunks(server), originalForced, "evaluation-world forced chunks");
            helper.assertValueEqual(stagingEntries(server), originalStaging, "evaluation staging entries");
            assertSourceChest(helper, room, originalChest);

            helper.assertValueEqual(click(level, pos, fixture.player(), ModItems.LAUNCHER_STICK.get()),
                    ItemInteractionResult.SUCCESS, "the ordinary launcher restored the machine");
            helper.assertValueEqual(level.getBlockState(pos), originalState, "restored machine state");
            var restored = level.getBlockEntity(pos);
            helper.assertTrue(restored != null, "restored machine must have a block entity");
            helper.assertValueEqual(restored.saveWithFullMetadata(level.registryAccess()), originalNbt,
                    "restored machine data (including room binding and owner)");
            helper.assertTrue(!FactoryIndexSavedData.get(server).snapshotAll().containsKey(room.code()),
                    "the reverted factory must leave the room index");
            assertSourceChest(helper, room, originalChest);
        } finally {
            // The baseline starts a real evaluation; cancel before its next tick can start cloning.
            cancelEvaluator(level, pos, fixture.player());
        }
        helper.succeed();
    }

    private static void assertPortStartsEvaluation(GameTestHelper helper, Block port, boolean farParallel)
            throws Exception {
        var fixture = fixture(helper, farParallel ? 21 : 3);
        var room = fixture.room();
        var level = helper.getLevel();
        var server = level.getServer();
        var pos = helper.absolutePos(MACHINE);
        var originalState = level.getBlockState(pos);
        var portPos = room.inside();
        if (farParallel) {
            room.level().setBlockAndUpdate(portPos, ModBlocks.INPUT.get().defaultBlockState());
            portPos = portPos.offset(16, 0, 0);
            helper.assertTrue(!new ChunkPos(room.inside()).equals(new ChunkPos(portPos)),
                    "the configured parallel input must be in a different chunk from the first port");
        }
        room.level().setBlockAndUpdate(portPos, port.defaultBlockState());
        helper.assertTrue(room.level().getBlockState(portPos).is(port), "source port was placed");
        if (farParallel) {
            var parallel = (ParallelInputBlockEntity) room.level().getBlockEntity(portPos);
            parallel.toggleItemFilter(BuiltInRegistries.ITEM.getKey(Items.COAL), new ItemStack(Items.COAL));
            parallel.toggleItemFilter(BuiltInRegistries.ITEM.getKey(Items.IRON_INGOT), new ItemStack(Items.IRON_INGOT));
        }

        var manager = EvaluationManager.INSTANCE;
        try {
            helper.assertValueEqual(click(level, pos, fixture.player(), ModItems.LAUNCHER_STICK.get()),
                    ItemInteractionResult.CONSUME, "the bound machine consumed the launcher click");
            helper.assertBlockPresent(ModBlocks.EVALUATOR.get(), MACHINE);
            helper.assertTrue(level.getBlockEntity(pos) instanceof EvaluatorBlockEntity,
                    "a room with an evaluation port must install an evaluator");
            var session = manager.sessionByRoom(server, room.code()).orElse(null);
            helper.assertTrue(session != null, "port room must start an evaluation session");
            helper.assertValueEqual(session.state(), EvaluationSession.State.EVICTING_PLAYERS,
                    "evaluation must begin in the original eviction phase");
            helper.assertValueEqual(session.machinePos(), GlobalPos.of(level.dimension(), pos), "session machine");
            helper.assertValueEqual(session.branchCount(), farParallel ? 2 : 1, "evaluation branch count");
        } finally {
            cancelEvaluator(level, pos, fixture.player());
        }
        helper.succeedWhen(() -> {
            helper.assertValueEqual(level.getBlockState(pos), originalState, "cancelled evaluation restored the machine");
            helper.assertTrue(!manager.isRoomLocked(server, room.code()), "cancelled evaluation must release the room");
        });
    }

    private static void assertSourceChest(GameTestHelper helper, Room room, CompoundTag original) {
        helper.assertTrue(room.level().getBlockState(room.inside()).is(Blocks.CHEST), "source chest block changed");
        var current = room.level().getBlockEntity(room.inside());
        helper.assertTrue(current instanceof ChestBlockEntity, "source chest block entity changed");
        helper.assertValueEqual(current.saveWithFullMetadata(room.level().registryAccess()), original,
                "source chest data (including marker stack) must not change");
    }

    private static ItemInteractionResult click(ServerLevel level, BlockPos pos, ServerPlayer player, Item item) {
        var stack = new ItemStack(item);
        player.setItemInHand(InteractionHand.MAIN_HAND, stack);
        var hit = new BlockHitResult(Vec3.atCenterOf(pos).add(0, 0.5, 0), Direction.UP, pos, false);
        return level.getBlockState(pos).useItemOn(stack, level, player, InteractionHand.MAIN_HAND, hit);
    }

    private static void cancelEvaluator(ServerLevel level, BlockPos pos, ServerPlayer player) {
        var state = level.getBlockState(pos);
        if (state.is(ModBlocks.EVALUATOR.get())) {
            EvaluationManager.INSTANCE.onBlockBreak(new BlockEvent.BreakEvent(level, pos, state, player));
        }
    }

    private static Map<ResourceLocation, Set<Long>> evaluationForcedChunks(MinecraftServer server) {
        Map<ResourceLocation, Set<Long>> chunks = new HashMap<>();
        for (var level : server.getAllLevels()) {
            if (ParallelEvaluationWorlds.isAnyEvaluationWorld(level.dimension())) {
                chunks.put(level.dimension().location(), Set.copyOf(level.getForcedChunks()));
            }
        }
        return chunks;
    }

    private static List<String> stagingEntries(MinecraftServer server) throws IOException {
        var root = server.getWorldPath(LevelResource.ROOT).resolve("data/createcmpor/evaluation-staging");
        if (Files.notExists(root)) {
            return List.of();
        }
        try (var entries = Files.list(root)) {
            return entries.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    // GameTest has the CM runtime mod but not main's compileOnly CM API; reflect only in fixture setup.
    private static Fixture fixture(GameTestHelper helper, int width) throws ReflectiveOperationException {
        var level = helper.getLevel();
        helper.assertTrue(level.getServer() instanceof GameTestServer, "CM fixtures require an isolated GameTestServer");
        var player = new FakePlayer(level, new GameProfile(UUID.randomUUID(), "cmpor_test"));
        var templateType = Class.forName("dev.compactmods.machines.api.room.template.RoomTemplate");
        var builder = templateType.getMethod("builder").invoke(null);
        var builderType = builder.getClass();
        builderType.getMethod("withInternalSize", int.class, int.class, int.class).invoke(builder, width, 3, 4);
        builderType.getMethod("withFloor", net.minecraft.world.level.block.state.BlockState.class)
                .invoke(builder, Blocks.STONE.defaultBlockState());
        var template = builderType.getMethod("build").invoke(builder);
        var api = Class.forName("dev.compactmods.machines.api.CompactMachines");
        var newRoom = api.getMethod("newRoom", MinecraftServer.class, templateType, UUID.class);
        var room = newRoom.invoke(null, player.server, template, player.getUUID());
        var roomType = newRoom.getReturnType();
        var boundaries = roomType.getMethod("boundaries");
        var inner = (AABB) boundaries.getReturnType().getMethod("innerBounds").invoke(boundaries.invoke(room));
        var fixtureRoom = new Room((ServerLevel) roomType.getMethod("level").invoke(room),
                (String) roomType.getMethod("code").invoke(room),
                BlockPos.containing(inner.minX, inner.minY + 1, inner.minZ));

        var machineId = ResourceLocation.fromNamespaceAndPath("compactmachines", "machine");
        var pos = helper.absolutePos(MACHINE);
        var state = BuiltInRegistries.BLOCK.get(machineId).defaultBlockState();
        helper.assertTrue(!state.isAir(), "real Compact Machines bound block is registered");
        level.setBlockAndUpdate(pos, state);
        var machine = level.getBlockEntity(pos);
        helper.assertTrue(machine != null, "real Compact Machines bound block has a block entity");
        var type = machine.getClass();
        type.getMethod("setOwner", UUID.class).invoke(machine, player.getUUID());
        type.getMethod("setConnectedRoom", String.class).invoke(machine, fixtureRoom.code());
        helper.assertValueEqual(type.getMethod("connectedRoom").invoke(machine), fixtureRoom.code(), "fixture room binding");
        return new Fixture(player, fixtureRoom);
    }

    private record Fixture(ServerPlayer player, Room room) { }

    private record Room(ServerLevel level, String code, BlockPos inside) { }
}
