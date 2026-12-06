package com.yansunsky.createcmpor.evaluation;

import com.mojang.authlib.GameProfile;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.contraptions.bearing.MechanicalBearingBlockEntity;
import com.simibubi.create.content.processing.burner.BlazeBurnerBlock;
import com.simibubi.create.content.processing.burner.BlazeBurnerBlock.HeatLevel;
import com.simibubi.create.content.processing.burner.BlazeBurnerBlockEntity;
import com.simibubi.create.content.processing.burner.BlazeBurnerBlockEntity.FuelType;
import com.yansunsky.createcmpor.CreateCMPOR;
import com.yansunsky.createcmpor.block.EvaluatorBlockEntity;
import com.yansunsky.createcmpor.block.FactoryBlockEntity;
import com.yansunsky.createcmpor.block.OutputBlockEntity;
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
import net.minecraft.world.level.block.DirectionalBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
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
import java.util.concurrent.CompletableFuture;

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

    @GameTest(template = TEMPLATE, batch = "purification_heat", timeoutTicks = 12000)
    public static void purification_clears_only_replica_heat_and_installs_a_nonzero_rate(GameTestHelper helper)
            throws Exception {
        assertCopiedHeat(helper, true, false);
    }

    @GameTest(template = TEMPLATE, batch = "purification_heat", timeoutTicks = 12000)
    public static void regular_launcher_preserves_replica_heat(GameTestHelper helper) throws Exception {
        assertCopiedHeat(helper, false, false);
    }

    @GameTest(template = TEMPLATE, batch = "purification_heat", timeoutTicks = 12000)
    public static void purification_fallback_preserves_heat_in_moving_rooms(GameTestHelper helper) throws Exception {
        assertCopiedHeat(helper, true, true);
    }

    private static void assertCopiedHeat(GameTestHelper helper, boolean purified, boolean moving) throws Exception {
        var fixture = fixture(helper, 11, 9);
        var room = fixture.room();
        var server = helper.getLevel().getServer();
        var port = room.inside();
        if (moving) {
            placeBearing(helper, room, 4, true);
        } else {
            room.level().setBlockAndUpdate(port, ModBlocks.OUTPUT.get().defaultBlockState());
        }
        var normal = port.east(1);
        var special = port.east(2);
        var creative = port.east(3);
        var cold = port.east(4);
        var empty = port.east(5);
        placeBurner(room.level(), normal, HeatLevel.KINDLED, FuelType.NORMAL, 16000, false);
        placeBurner(room.level(), special, HeatLevel.SEETHING, FuelType.SPECIAL, 16000, false);
        placeBurner(room.level(), creative, HeatLevel.SEETHING, FuelType.NONE, 0, true);
        placeBurner(room.level(), cold, HeatLevel.SMOULDERING, FuelType.NONE, 0, false);
        placeBurner(room.level(), empty, HeatLevel.NONE, FuelType.NONE, 0, false);

        Item launcher = purified ? ModItems.PURIFICATION_STICK.get() : ModItems.LAUNCHER_STICK.get();
        helper.assertValueEqual(click(helper.getLevel(), helper.absolutePos(MACHINE), fixture.player(), launcher),
                ItemInteractionResult.CONSUME, "the real machine accepts the launcher");
        var session = EvaluationManager.INSTANCE.sessionByRoom(server, room.code()).orElseThrow();
        boolean shouldClear = purified && !moving;
        helper.onEachTick(() -> {
            if (session.state() == EvaluationSession.State.EVALUATING && helper.getTick() % 20 == 0) {
                var replica = server.getLevel(session.manifest().targetDimension());
                if (replica.getBlockEntity(port) instanceof OutputBlockEntity output) {
                    output.getItemHandler().insertItem(0, new ItemStack(Items.COPPER_INGOT), false);
                }
            }
        });
        helper.startSequence().thenWaitUntil(() -> {
            helper.assertValueEqual(session.state(), EvaluationSession.State.PUBLISHED,
                    "replica is published before sampling begins");
            var replica = server.getLevel(session.manifest().targetDimension());
            assertBurner(helper, replica, normal, shouldClear ? HeatLevel.SMOULDERING : HeatLevel.KINDLED,
                    shouldClear ? FuelType.NONE : FuelType.NORMAL, false);
            assertBurner(helper, replica, special, shouldClear ? HeatLevel.SMOULDERING : HeatLevel.SEETHING,
                    shouldClear ? FuelType.NONE : FuelType.SPECIAL, false);
            assertBurner(helper, replica, creative, shouldClear ? HeatLevel.SMOULDERING : HeatLevel.SEETHING,
                    FuelType.NONE, !shouldClear);
            assertBurner(helper, replica, cold, HeatLevel.SMOULDERING, FuelType.NONE, false);
            assertBurner(helper, replica, empty, HeatLevel.NONE, FuelType.NONE, false);
        }).thenWaitUntil(() -> {
            helper.assertBlockPresent(ModBlocks.FACTORY.get(), MACHINE);
            var factory = (FactoryBlockEntity) helper.getLevel().getBlockEntity(helper.absolutePos(MACHINE));
            var save = factory.saveWithoutMetadata(helper.getLevel().registryAccess());
            var mode = save.getList("modes", net.minecraft.nbt.Tag.TAG_COMPOUND).getCompound(0);
            if (shouldClear) {
                helper.assertValueEqual(mode.getString("verdict"), "RATE", "AUTO chooses RATE with empty S0");
                var rates = mode.getCompound("output_item_rates");
                helper.assertTrue(rates.getAllKeys().stream().anyMatch(key -> Math.abs(rates.getDouble(key) - 0.05) < 0.001),
                        "one copper ingot per second must be retained in the installed rate");
            }
            assertBurner(helper, room.level(), normal, HeatLevel.KINDLED, FuelType.NORMAL, false);
            assertBurner(helper, room.level(), special, HeatLevel.SEETHING, FuelType.SPECIAL, false);
            assertBurner(helper, room.level(), creative, HeatLevel.SEETHING, FuelType.NONE, true);
        }).thenSucceed();
    }

    private static void placeBurner(ServerLevel level, BlockPos pos, HeatLevel heat, FuelType fuel,
                                    int remaining, boolean creative) {
        level.setBlockAndUpdate(pos, AllBlocks.BLAZE_BURNER.getDefaultState().setValue(BlazeBurnerBlock.HEAT_LEVEL, heat));
        if (heat == HeatLevel.NONE) {
            return;
        }
        var burner = (BlazeBurnerBlockEntity) level.getBlockEntity(pos);
        CompoundTag tag = burner.saveWithoutMetadata(level.registryAccess());
        tag.putInt("fuelLevel", fuel.ordinal());
        tag.putInt("burnTimeRemaining", remaining);
        tag.putBoolean("isCreative", creative);
        burner.loadWithComponents(tag, level.registryAccess());
        burner.setChanged();
    }

    private static void assertBurner(GameTestHelper helper, ServerLevel level, BlockPos pos, HeatLevel heat,
                                     FuelType fuel, boolean creative) {
        var state = level.getBlockState(pos);
        helper.assertTrue(AllBlocks.BLAZE_BURNER.has(state), "burner was copied at " + pos);
        helper.assertValueEqual(state.getValue(BlazeBurnerBlock.HEAT_LEVEL), heat, "burner block heat at " + pos);
        if (heat == HeatLevel.NONE) {
            helper.assertTrue(level.getBlockEntity(pos) == null, "empty burner has no block entity");
            return;
        }
        helper.assertTrue(level.getBlockEntity(pos) instanceof BlazeBurnerBlockEntity, "burner block entity at " + pos);
        var burner = (BlazeBurnerBlockEntity) level.getBlockEntity(pos);
        helper.assertValueEqual(burner.getActiveFuel(), fuel, "burner active fuel at " + pos);
        helper.assertValueEqual(burner.getRemainingBurnTime() > 0, fuel != FuelType.NONE, "burner remaining ticks at " + pos);
        helper.assertValueEqual(burner.isCreative(), creative, "burner creative flag at " + pos);
    }

    @GameTest(template = TEMPLATE, batch = "preparation_recovery", timeoutTicks = 12000)
    public static void room_safe_bearing_evaluates_and_solidifies(GameTestHelper helper) throws Exception {
        var fixture = fixture(helper, 11, 9);
        var level = helper.getLevel();
        var pos = helper.absolutePos(MACHINE);
        placeBearing(helper, fixture.room(), 4, true);
        var session = startEvaluation(helper, fixture, pos);

        helper.startSequence()
                .thenWaitUntil(() -> helper.assertValueEqual(session.state(), EvaluationSession.State.EVALUATING,
                        "wall-safe bearing must pass cold inspection and enter sampling"))
                .thenWaitUntil(() -> {
                    helper.assertBlockPresent(ModBlocks.FACTORY.get(), MACHINE);
                    var factory = (FactoryBlockEntity) level.getBlockEntity(pos);
                    helper.assertValueEqual(factory.getRoomCode(), fixture.room().code(), "evaluated factory room ID");
                    helper.assertTrue(factory.isInstalled() && factory.hasRestoreData(), "factory retains undo data");
                    helper.assertTrue(!EvaluationManager.INSTANCE.isRoomLocked(level.getServer(), fixture.room().code()),
                            "successful factory must release the evaluation room lock");
                })
                .thenSucceed();
    }

    @GameTest(template = TEMPLATE, batch = "preparation_recovery", timeoutTicks = 4500)
    public static void crossing_bearing_rejection_rolls_back(GameTestHelper helper) throws Exception {
        var fixture = fixture(helper, 11, 9);
        var level = helper.getLevel();
        var pos = helper.absolutePos(MACHINE);
        placeBearing(helper, fixture.room(), 1, false);
        var originalState = level.getBlockState(pos);
        var originalNbt = level.getBlockEntity(pos).saveWithFullMetadata(level.registryAccess());
        var session = startEvaluation(helper, fixture, pos);

        helper.startSequence()
                .thenWaitUntil(() -> helper.assertValueEqual(session.state(), EvaluationSession.State.STAGING_SOURCE,
                        "test must reach cold source inspection"))
                .thenWaitUntil(() -> {
                    var manifest = session.manifest();
                    helper.assertTrue(!manifest.cleanupRecovery().blocked(), "source rejection froze cleanup");
                    helper.assertTrue(!manifest.targetWriteIntent(), "a wall-crossing bearing must not publish");
                    assertRestoredMachine(helper, level, pos, originalState, originalNbt);
                    helper.assertValueEqual(session.rollbackMessageKey(), "message.createcmpor.evaluation.clone_failed",
                            "rollback reports source validation failure");
                })
                // GameTest can advance thousands of ticks while the real disk worker is still writing.
                .thenExecute(() -> EvaluationStorageBridge.chunkStorage(level).flushWorker())
                .thenWaitUntil(() -> helper.assertTrue(
                        !EvaluationManager.INSTANCE.isRoomLocked(level.getServer(), fixture.room().code()),
                        "rejected evaluation must release the room lock"))
                .thenSucceed();
    }

    @GameTest(template = TEMPLATE, batch = "preparation_recovery", timeoutTicks = 3000)
    public static void mining_legacy_stalled_evaluator_restores_in_same_tick(GameTestHelper helper) throws Exception {
        var fixture = fixture(helper, 11);
        var room = fixture.room();
        var level = helper.getLevel();
        var server = level.getServer();
        var pos = helper.absolutePos(MACHINE);
        room.level().setBlockAndUpdate(room.inside(), ModBlocks.OUTPUT.get().defaultBlockState());
        level.getBlockEntity(pos).getPersistentData().putString("fixture", "preparation rollback metadata");
        var originalState = level.getBlockState(pos);
        var originalNbt = level.getBlockEntity(pos).saveWithFullMetadata(level.registryAccess());
        var session = startEvaluation(helper, fixture, pos);
        var data = EvaluationSavedData.get(server);
        var manifest = EvaluationManifest.create(session.id(), room.code(), room.level().dimension(),
                CreateCMPOR.EVAL_WORLD, level.getGameTime(), List.of(new ChunkPos(room.inside())), new AABB(room.inside()));
        manifest.cleanupRecovery().blockUnexpected(CleanupRecovery.STAGE_DRAIN_IO,
                CleanupRecovery.REASON_UNEXPECTED_FAILURE);
        session.setManifest(manifest);
        session.setState(EvaluationSession.State.CLEANING);
        EvaluationManager.INSTANCE.markEvaluatorPhase4(server, session);
        data.changed();
        EvaluationCloneManager.syncCritical(server, data);
        var saved = EvaluationCriticalJournal.read(server).sessions().stream()
                .filter(candidate -> session.id().equals(candidate.id())).findFirst().orElseThrow();
        helper.assertTrue(saved.manifest().cleanupRecovery().blocked(), "the old failure is persisted in the journal");

        var evaluatorState = level.getBlockState(pos);
        var stranger = new FakePlayer(level, new GameProfile(UUID.randomUUID(), "cmpor_stranger"));
        helper.assertTrue(NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(level, pos, evaluatorState, stranger)).isCanceled(),
                "a stranger cannot mine the evaluator");
        helper.assertTrue(manifest.cleanupRecovery().blocked(), "the stranger resumed the blocked transaction");

        manifest.setTargetWriteIntent(true);
        helper.assertTrue(NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(level, pos, evaluatorState, fixture.player())).isCanceled(),
                "the evaluator's break is intercepted");
        helper.assertBlockPresent(ModBlocks.EVALUATOR.get(), MACHINE);
        helper.assertTrue(manifest.cleanupRecovery().blocked(), "break resumed a transaction with target write intent");
        manifest.setTargetWriteIntent(false);
        data.changed();
        EvaluationCloneManager.syncCritical(server, data);

        var runtime = CleanupRecoveryGameTests.seedRuntime(session.id(), false);
        var pendingRead = new CompletableFuture<>();
        CleanupRecoveryGameTests.writeField(runtime, "sourceFuture", pendingRead);
        try {
            helper.assertTrue(NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(level, pos, evaluatorState, fixture.player())).isCanceled(),
                    "a break with pending staging IO is intercepted");
            helper.assertBlockPresent(ModBlocks.EVALUATOR.get(), MACHINE);
            helper.assertTrue(manifest.cleanupRecovery().blocked() && !pendingRead.isDone(),
                    "break must keep the blocked recovery and its unresolved read");
        } finally {
            pendingRead.complete(null);
        }

        helper.assertTrue(NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(level, pos, evaluatorState, fixture.player())).isCanceled(),
                "the normal block removal must be cancelled");
        assertRestoredMachine(helper, level, pos, originalState, originalNbt);
        helper.assertValueEqual(session.state(), EvaluationSession.State.ROLLING_BACK, "immediate rollback state");
        helper.assertTrue(EvaluationManager.INSTANCE.isRoomLocked(server, room.code()),
                "keep the room lock while the restored machine is being saved");
        EvaluationStorageBridge.chunkStorage(level).flushWorker();
        helper.succeedWhen(() -> helper.assertTrue(!EvaluationManager.INSTANCE.isRoomLocked(server, room.code()),
                "the restored machine's save must release the room lock"));
    }

    private static EvaluationSession startEvaluation(GameTestHelper helper, Fixture fixture, BlockPos pos) {
        var level = helper.getLevel();
        helper.assertValueEqual(click(level, pos, fixture.player(), ModItems.LAUNCHER_STICK.get()),
                ItemInteractionResult.CONSUME, "the bound machine consumed the launcher click");
        helper.assertBlockPresent(ModBlocks.EVALUATOR.get(), MACHINE);
        return EvaluationManager.INSTANCE.sessionByRoom(level.getServer(), fixture.room().code()).orElseThrow();
    }

    private static void placeBearing(GameTestHelper helper, Room room, int distanceFromWall, boolean fits) {
        var bearingPos = room.inside().offset(4, 0, distanceFromWall);
        room.level().setBlockAndUpdate(room.inside(), ModBlocks.OUTPUT.get().defaultBlockState());
        room.level().setBlockAndUpdate(bearingPos, AllBlocks.MECHANICAL_BEARING.getDefaultState()
                .setValue(DirectionalBlock.FACING, Direction.UP));
        var arm = bearingPos.above();
        for (int x = 0; x < 4; x++) {
            room.level().setBlockAndUpdate(arm.east(x), Blocks.SLIME_BLOCK.defaultBlockState());
        }
        var bearing = (MechanicalBearingBlockEntity) room.level().getBlockEntity(bearingPos);
        bearing.assemble();
        var moved = bearing.getMovedContraption();
        helper.assertTrue(bearing.isRunning() && moved != null, "Create must assemble a bearing entity");
        helper.assertValueEqual(moved.getContraption().getBlocks().size(), 4, "the arm has four blocks");
        double northEdge = moved.getZ() + 0.5 - Math.hypot(3.5, 0.5);
        helper.assertValueEqual(northEdge >= room.outerBounds().minZ, fits, "expected sweep at the room's north wall");
    }

    private static void assertRestoredMachine(GameTestHelper helper, ServerLevel level, BlockPos pos,
                                              net.minecraft.world.level.block.state.BlockState originalState,
                                              CompoundTag originalNbt) {
        helper.assertValueEqual(level.getBlockState(pos), originalState, "original block restored at the machine position");
        var restored = level.getBlockEntity(pos);
        helper.assertTrue(restored != null, "restored machine must have its block entity");
        helper.assertValueEqual(restored.saveWithFullMetadata(level.registryAccess()), originalNbt, "original machine NBT");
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

    private static Fixture fixture(GameTestHelper helper, int width) throws ReflectiveOperationException {
        return fixture(helper, width, 3);
    }

    private static Fixture fixture(GameTestHelper helper, int width, int depth) throws ReflectiveOperationException {
        var level = helper.getLevel();
        helper.assertTrue(level.getServer() instanceof GameTestServer, "CM fixtures require an isolated GameTestServer");
        var player = new FakePlayer(level, new GameProfile(UUID.randomUUID(), "cmpor_test"));
        var templateType = Class.forName("dev.compactmods.machines.api.room.template.RoomTemplate");
        var builder = templateType.getMethod("builder").invoke(null);
        var builderType = builder.getClass();
        builderType.getMethod("withInternalSize", int.class, int.class, int.class).invoke(builder, width, depth, 4);
        builderType.getMethod("withFloor", net.minecraft.world.level.block.state.BlockState.class)
                .invoke(builder, Blocks.STONE.defaultBlockState());
        var template = builderType.getMethod("build").invoke(builder);
        var api = Class.forName("dev.compactmods.machines.api.CompactMachines");
        var newRoom = api.getMethod("newRoom", MinecraftServer.class, templateType, UUID.class);
        var room = newRoom.invoke(null, player.server, template, player.getUUID());
        var roomType = newRoom.getReturnType();
        var boundaries = roomType.getMethod("boundaries");
        var roomBounds = boundaries.invoke(room);
        var inner = (AABB) boundaries.getReturnType().getMethod("innerBounds").invoke(roomBounds);
        var outer = (AABB) boundaries.getReturnType().getMethod("outerBounds").invoke(roomBounds);
        var fixtureRoom = new Room((ServerLevel) roomType.getMethod("level").invoke(room),
                (String) roomType.getMethod("code").invoke(room),
                BlockPos.containing(inner.minX, inner.minY + 1, inner.minZ), outer);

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

    private record Room(ServerLevel level, String code, BlockPos inside, AABB outerBounds) { }
}
