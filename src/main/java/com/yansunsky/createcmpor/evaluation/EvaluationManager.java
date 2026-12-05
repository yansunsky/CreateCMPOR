package com.yansunsky.createcmpor.evaluation;

import com.yansunsky.createcmpor.util.VirtualMachineErrors;

import com.yansunsky.createcmpor.Config;
import com.yansunsky.createcmpor.CreateCMPOR;
import com.yansunsky.createcmpor.block.EvaluatorBlockEntity;
import com.yansunsky.createcmpor.block.FactoryBlockEntity;
import com.yansunsky.createcmpor.block.ParallelInputBlockEntity;
import com.yansunsky.createcmpor.init.ModBlocks;
import com.yansunsky.createcmpor.init.ModItems;
import dev.compactmods.machines.api.CompactMachines;
import dev.compactmods.machines.api.dimension.CompactDimension;
import dev.compactmods.machines.api.room.RoomInstance;
import dev.compactmods.machines.room.RoomHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** 管理 Phase 3 的持久化冻结事务。 */
public final class EvaluationManager {
    public static final EvaluationManager INSTANCE = new EvaluationManager();

    private static final int UNLOAD_TIMEOUT_TICKS = 200;
    /**
     * 落盘探测的等待上限（tick）。
     *
     * <p>卡顿服上 {@code processUnloads} 受 {@code hasMoreTime} 预算限制，一个区块从
     * 「等待卸载」到「真正 save 完」可能滞后数分钟，但评估事务不能无限挂起。
     * 超时后按 {@code source_not_persisted} 回滚并把证据写进日志——这正是
     * 0.5.4 那 24 次失败的场景，现在应当给出**可诊断**的原因而不是笼统的克隆失败。</p>
     */
    private static final int PERSIST_PROBE_TIMEOUT_TICKS = 400;
    private static final int PLAYER_EXIT_TIMEOUT_TICKS = 100;
    private static final int PLAYER_EXIT_FALLBACK_TICKS = 40;
    private static final int JOURNAL_RETRY_TICKS = 100;

    private final Map<UUID, EvictionAttempt> playersBeingEvicted = new HashMap<>();
    private final Map<UUID, CompletableFuture<Void>> rollbackWrites = new HashMap<>();
    /** 落盘探测的在途 future（按会话）；探测只读，不会被取消，完成后由 tick 消费。 */
    private final Map<UUID, CompletableFuture<EvaluationStorageBridge.PersistProbeReport>> persistProbes =
            new HashMap<>();
    private MinecraftServer persistenceServer;
    private boolean journalFenced;
    private boolean readRecoveryPending;
    private int journalRetryTicks;

    private EvaluationManager() {
    }

    public StartResult start(ServerPlayer player, GlobalPos machinePos, String roomCode, ItemStack launcher) {
        MinecraftServer server = player.server;
        observePendingFatalErrors();
        if (isJournalFenced(server)) {
            return StartResult.failure(journalUnavailableMessage());
        }
        try {
            return startUnfenced(player, machinePos, roomCode, launcher);
        } catch (EvaluationCriticalJournal.PersistenceException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            fenceCriticalJournal(server, exception);
            return StartResult.failure(journalUnavailableMessage());
        }
    }

    private StartResult startUnfenced(ServerPlayer player, GlobalPos machinePos, String roomCode, ItemStack launcher) {
        MinecraftServer server = player.server;
        EvaluationSavedData data = EvaluationSavedData.get(server);
        if (data.sessionByRoom(roomCode).isPresent() || data.sessionByMachine(machinePos).isPresent()) {
            return StartResult.failure(Component.translatable("message.createcmpor.evaluation.already_running"));
        }
        RoomInstance room = CompactMachines.room(server, roomCode).orElse(null);
        if (room == null) {
            return StartResult.failure(Component.translatable("message.createcmpor.evaluation.room_missing", roomCode));
        }
        ServerLevel roomLevel = room.level();
        if (roomLevel == null) {
            return StartResult.failure(Component.translatable("message.createcmpor.evaluation.dimension_missing"));
        }
        // 闸门（0.5.0，T2b）：一个房间只允许一台工厂。
        // 铁律 I1 只覆盖"单次评估 → 一台工厂"，这里补上**时间维度**：registerFactory 是覆盖写、
        // factoryForRoom 只返回 index[0]、防复制护栏也只自动还原那一台 ⇒ 若允许同一房间反复评估，
        // 每次都会固化出新的一台，而索引与护栏只记得最后一台 ⇒ 多台满配工厂永久留产、
        // 且"进空间搬走原机器"的护栏只挡得住一台。
        // 放在评估最前面（而非固化前）：这里是唯一入口，早失败避免让玩家白等 60~120 秒的完整评估。
        if (existingFactory(server, roomCode).isPresent()) {
            return StartResult.failure(Component.translatable(
                    "message.createcmpor.evaluation.room_already_solidified"));
        }

        ServerLevel machineLevel = server.getLevel(machinePos.dimension());
        if (machineLevel == null) {
            return StartResult.failure(Component.translatable("message.createcmpor.evaluation.dimension_missing"));
        }
        BlockEntity machineBlockEntity = machineLevel.getBlockEntity(machinePos.pos());
        if (machineBlockEntity == null) {
            return StartResult.failure(Component.translatable("message.createcmpor.evaluation.machine_missing"));
        }

        RoomPorts ports = scanRoomPorts(roomLevel, room.boundaries().outerBounds());
        if (machineBlockEntity.isRemoved()) {
            return StartResult.failure(Component.translatable("message.createcmpor.evaluation.machine_missing"));
        }
        BlockState originalState = machineLevel.getBlockState(machinePos.pos());
        EvaluationSession session = new EvaluationSession(
                UUID.randomUUID(), player.getUUID(), machinePos, roomCode, originalState,
                machineBlockEntity.saveWithFullMetadata(machineLevel.registryAccess()));
        if (!ports.present()) {
            return solidifyWithoutEvaluation(player, data, session, machineLevel, room, launcher);
        }
        session.setBranchCount(ports.branchCount());
        // 净化评估：发起人用的是净化启动棒（配置关闭时等同普通启动棒，不留痕迹）
        boolean purificationEnabled;
        try {
            purificationEnabled = Config.ENABLE_PURIFICATION.get();
        } catch (RuntimeException ignored) {
            VirtualMachineErrors.rethrowIfPresent(ignored);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(ignored);
            purificationEnabled = true;
        }
        if (purificationEnabled && launcher.is(ModItems.PURIFICATION_STICK.get())) {
            session.setPurified(true);
            CreateCMPOR.LOGGER.info("评估会话 {} 为净化评估（发起人 {}）", session.id(), player.getGameProfile().getName());
        }
        data.put(session);
        try {
            flushTransactions(server);
            installEvaluator(machineLevel, session);
            transition(data, session, EvaluationSession.State.EVALUATOR_INSTALLED);
            transition(data, session, EvaluationSession.State.EVICTING_PLAYERS);
            // 0.5.9 耐久制：扣耐久放在**所有可能失败的动作之后** ⇒ 失败时自然不扣，
            // 也就不需要任何「退还启动棒」的回滚逻辑（这正是旧「消耗 + 退还」机制的全部复杂度来源）。
            // 创造模式免扣、耐久附魔、爆装消失都由 ItemStack.hurtAndBreak 原生处理，不必自己判。
            launcher.hurtAndBreak(1, machineLevel, player, item -> {
            });
            return StartResult.success(session);
        } catch (RuntimeException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            CreateCMPOR.LOGGER.error("无法建立评估会话 {}", session.id(), exception);
            rollback(server, data, session,
                    "message.createcmpor.evaluation.start_failed");
            return StartResult.failure(Component.translatable("message.createcmpor.evaluation.start_failed"));
        }
    }

    /**
     * 闸门（0.5.0，T2b）：该房间是否**已存在实际仍在的工厂**。
     *
     * <p><b>判据落在"实体仍在"而不是"索引里有记录"</b>：索引存的是 {@link GlobalPos}，可能是残留条目
     * ——任何没走 {@code FactoryBlock.removeFromFactoryIndex} 的移除（世界编辑、区块回档、
     * {@code /setblock} 等）都会留下它。只有该维度、该位置**当前仍是 {@link FactoryBlockEntity}**
     * 才算命中；维度未加载、区块未加载、方块已被挖走一律视为"不存在"，
     * 避免一条残留索引把该房间的合法重评永久误判成复制。</p>
     *
     * <p>用 {@link FactoryIndexSavedData#snapshotAll()} 而不是多位置遗留 API：旧档的多工厂组
     * （{@code factory_count > 1}）在索引里是**多条位置**，闸门语义就是"这个房间有没有工厂"，
     * 因此任一位置仍有工厂即算命中（旧档玩家需先用启动棒整组还原、或挖走、或用
     * {@code /ccmpor factory legacy} 清理，才能重新评估）。{@code snapshotAll()} 返回副本，
     * 且不是 {@code @Deprecated} 的遗留 API。</p>
     *
     * <p>玩家**挖走**工厂时 {@code FactoryBlock.removeFromFactoryIndex} 会摘掉索引条目 ⇒ 该路径
     * 自然放行，符合预期（他手里那台仍是自己的"工厂"分支）。</p>
     *
     * <p>⚠️ 注意：护栏 {@link AntiDupeSpaceEntryHandler} 是**索引驱动**的（拿 roomCode 去查
     * {@code factoryForRoom}），而"挖走"恰好把索引条目摘掉 ⇒ <b>物品形态的工厂在护栏眼里不存在</b>，
     * 玩家此后从非机器入口进房间不会被拦。这是护栏自身的**结构性缺口**（既有、非本闸门引入），
     * 记档于 {@code docs/48} 的 <b>R-7</b>；<b>本闸门不覆盖它</b>——闸门只看"世界里还有没有实体工厂"，
     * 看不到玩家背包。</p>
     *
     * @return 仍在的工厂位置；该房间没有仍在的工厂返回 {@link Optional#empty()}
     */
    private static Optional<GlobalPos> existingFactory(MinecraftServer server, String roomCode) {
        List<GlobalPos> positions = FactoryIndexSavedData.get(server).snapshotAll().get(roomCode);
        if (positions == null) {
            return Optional.empty();
        }
        for (GlobalPos candidate : positions) {
            ServerLevel level = server.getLevel(candidate.dimension());
            if (level == null || !level.isLoaded(candidate.pos())) {
                continue;
            }
            if (level.getBlockEntity(candidate.pos()) instanceof FactoryBlockEntity) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    /** 与评估副本使用同一房间范围。即使接口尚未配置或未激活，也要评估。 */
    private static RoomPorts scanRoomPorts(ServerLevel level, AABB bounds) {
        BlockPos min = BlockPos.containing(bounds.minX, bounds.minY, bounds.minZ);
        BlockPos max = BlockPos.containing(bounds.maxX - 1.0E-5, bounds.maxY - 1.0E-5, bounds.maxZ - 1.0E-5);
        boolean present = false;
        int branchCount = 1;
        for (BlockPos pos : BlockPos.betweenClosed(min, max)) {
            // 读取实际区块；未加载的区块不能当作空气，且端口存在性不依赖其方块实体。
            BlockState state = level.getBlockState(pos);
            if (state.is(ModBlocks.PARALLEL_INPUT.get())) {
                present = true;
                if (level.getBlockEntity(pos) instanceof ParallelInputBlockEntity parallel) {
                    branchCount = Math.max(branchCount, parallel.configuredItemCount());
                }
            } else if (state.is(ModBlocks.INPUT.get()) || state.is(ModBlocks.OUTPUT.get())
                    || state.is(ModBlocks.STRESS_INPUT.get()) || state.is(ModBlocks.STRESS_OUTPUT.get())) {
                present = true;
            }
        }
        return new RoomPorts(present, branchCount);
    }

    private record RoomPorts(boolean present, int branchCount) {
    }

    private StartResult solidifyWithoutEvaluation(ServerPlayer player, EvaluationSavedData data,
                                                  EvaluationSession session, ServerLevel machineLevel,
                                                  RoomInstance room, ItemStack launcher) {
        // 同一次交互内持有房间锁。成功时原机镜像随工厂存在同一区块，失败时由原回滚流程接管。
        data.put(session);
        try {
            EvaluationCloneManager.installPortlessFactory(machineLevel, session, room);
        } catch (RuntimeException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            FactoryIndexSavedData.get(player.server).removeFactoryPosition(session.roomCode(), session.machinePos());
            CreateCMPOR.LOGGER.error("无法直接固化房间 {}", session.roomCode(), exception);
            rollback(player.server, data, session, "message.createcmpor.evaluation.start_failed");
            return StartResult.failure(Component.translatable("message.createcmpor.evaluation.start_failed"));
        }
        data.remove(session.id());
        launcher.hurtAndBreak(1, machineLevel, player, item -> {
        });
        return StartResult.solidified();
    }

    public boolean isRoomLocked(MinecraftServer server, String roomCode) {
        return EvaluationSavedData.get(server).sessionByRoom(roomCode).isPresent();
    }

    public boolean isMachineLocked(MinecraftServer server, GlobalPos machinePos) {
        return EvaluationSavedData.get(server).sessionByMachine(machinePos).isPresent();
    }

    public Optional<EvaluationSession> sessionByRoom(MinecraftServer server, String roomCode) {
        return EvaluationSavedData.get(server).sessionByRoom(roomCode);
    }

    public Optional<EvaluationSession> sessionAt(MinecraftServer server, GlobalPos position) {
        if (!CompactDimension.LEVEL_KEY.equals(position.dimension())) {
            return Optional.empty();
        }
        Optional<String> roomCode = CompactMachines.chunkManager().findRoomByChunk(new ChunkPos(position.pos()));
        return roomCode.flatMap(code -> EvaluationSavedData.get(server).sessionByRoom(code));
    }

    public void onServerTick(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        observePendingFatalErrors();
        if (isJournalFenced(server)) {
            if (journalRetryTicks > 0) {
                journalRetryTicks--;
            }
            if (journalRetryTicks == 0) {
                retryCriticalJournal(server);
            }
            return;
        }
        try {
            tickSessions(server, EvaluationSavedData.get(server));
        } catch (EvaluationCriticalJournal.PersistenceException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            fenceCriticalJournal(server, exception);
        }
    }

    private void tickSessions(MinecraftServer server, EvaluationSavedData data) {
        for (EvaluationSession session : data.sessions()) {
            try {
                tickSession(server, data, session);
            } catch (RuntimeException exception) {
                VirtualMachineErrors.rethrowIfPresent(exception);
                EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
                CreateCMPOR.LOGGER.error("评估会话 {} 执行失败，开始回滚", session.id(), exception);
                failSession(server, data, session,
                        "message.createcmpor.evaluation.runtime_failed");
            }
        }
    }

    public void onServerStarted(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        persistenceServer = server;
        journalFenced = true;
        readRecoveryPending = true;
        journalRetryTicks = 0;
        observePendingFatalErrors();
        retryCriticalJournal(server);
    }

    private void recoverNonCriticalSessions(MinecraftServer server, EvaluationSavedData data) {
        List<EvaluationSession> sessions = new ArrayList<>(data.sessions());
        if (!sessions.isEmpty()) {
            CreateCMPOR.LOGGER.warn("检测到 {} 个未完成评估会话，开始恢复", sessions.size());
        }
        for (EvaluationSession session : sessions) {
            if (session.hasPhase4Manifest()) {
                continue;
            }
            // Recovery commits no new IO in the fence-release tick. The next normal tick owns rollback.
            session.setRollbackMessageKey("message.createcmpor.evaluation.recovered_after_restart");
            session.setState(EvaluationSession.State.ROLLING_BACK);
            data.changed();
        }
    }

    /**
     * 评估方块被玩家破坏：把「破坏」接管为还原流程而不是普通移除。
     *
     * <ul>
     *   <li>存在活跃会话：只有会话发起人（owner）或管理员（op）能破坏；破坏 = 主动取消评估，
     *       走 failSession 状态机回滚（清理副本/票据后恢复原机器并退还启动棒）。</li>
     *   <li>孤立评估方块（无会话，如服务器重启后恢复中断残留）：优先用方块实体自带的原机器镜像
     *       直接恢复（{@link #restoreOrphanEvaluator}），任何玩家破坏都会触发；镜像缺失时允许直接移除。</li>
     *   <li>曾进入 Phase 4 且已失去会话/清理 journal 的孤立方块仍保留管理员门禁
     *       （见 orphan_cleanup_required），防止在残留副本状态不明时误恢复。</li>
     * </ul>
     */
    public void onBlockBreak(BlockEvent.BreakEvent event) {
        if (!event.getState().is(ModBlocks.EVALUATOR.get())) {
            return;
        }
        event.setCanceled(true);
        if (!(event.getPlayer() instanceof ServerPlayer player)) {
            return;
        }
        observePendingFatalErrors();
        if (isJournalFenced(player.server)) {
            player.displayClientMessage(journalUnavailableMessage(), false);
            return;
        }
        try {
            onBlockBreakUnfenced(event);
        } catch (EvaluationCriticalJournal.PersistenceException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            fenceCriticalJournal(player.server, exception);
            player.displayClientMessage(journalUnavailableMessage(), false);
        }
    }

    private void onBlockBreakUnfenced(BlockEvent.BreakEvent event) {
        if (!(event.getPlayer() instanceof ServerPlayer player)
                || !(event.getLevel() instanceof ServerLevel level) || level != player.serverLevel()
                || !level.getBlockState(event.getPos()).is(ModBlocks.EVALUATOR.get())) {
            return;
        }
        boolean operator = player.hasPermissions(2);

        EvaluationSavedData data = EvaluationSavedData.get(player.server);
        GlobalPos machinePos = GlobalPos.of(level.dimension(), event.getPos());
        Optional<EvaluationSession> session = data.sessionByMachine(machinePos);
        if (session.isPresent()) {
            if (!operator && !session.get().owner().equals(player.getUUID())) {
                player.displayClientMessage(
                        Component.translatable("message.createcmpor.evaluation.protected"), true);
                return;
            }
            EvaluationSession active = session.get();
            if (active.state() == EvaluationSession.State.ROLLING_BACK || evaluatorMissing(player.server, active)) {
                return;
            }
            cancelByBreak(player.server, data, active);
            return;
        }

        if (!(level.getBlockEntity(event.getPos()) instanceof EvaluatorBlockEntity evaluator)) {
            // 无方块实体（无镜像可恢复）：允许直接移除残留标记
            event.setCanceled(false);
            return;
        }
        if (evaluator.isPhase4CleanupRequired()) {
            if (!operator) {
                player.displayClientMessage(
                        Component.translatable("message.createcmpor.evaluation.protected"), true);
                return;
            }
            player.displayClientMessage(
                    Component.translatable("message.createcmpor.evaluation.orphan_cleanup_required"), false);
            return;
        }
        if (restoreOrphanEvaluator(level, evaluator)) {
            player.displayClientMessage(
                    Component.translatable("message.createcmpor.evaluation.orphan_restored"), false);
            return;
        }
        // 镜像缺失且无法恢复：允许直接移除残留标记（原机器只能重建）
        event.setCanceled(false);
        player.displayClientMessage(
                Component.translatable("message.createcmpor.evaluation.orphan_removed"), false);
    }

    private void cancelByBreak(MinecraftServer server, EvaluationSavedData data, EvaluationSession session) {
        String messageKey = "message.createcmpor.evaluation.cancelled_by_break";
        if (session.state() != EvaluationSession.State.CLEANING) {
            failSession(server, data, session, messageKey);
        } else if (session.branchTransitionPending()) {
            session.clearBranchTransitionPending();
            session.setRollbackMessageKey(messageKey);
            data.changed();
            EvaluationCloneManager.syncCritical(server, data);
        }
        if (session.state() != EvaluationSession.State.CLEANING
                || !EvaluationCloneManager.isUnpublishedPreparation(session)) {
            return;
        }
        if (isLegacyStagingRejection(session.manifest()) && resumeCleanup(server, session.id()).resumed() == 0) {
            return;
        }
        EvaluationCloneManager.INSTANCE.finishUnpublishedPreparationOnBreak(server, data, session);
        if (session.state() == EvaluationSession.State.ROLLING_BACK) {
            rollback(server, data, session, messageKey);
        }
    }

    /** Older versions saved a source validation rejection as an unexpected failure while draining staging IO. */
    private static boolean isLegacyStagingRejection(EvaluationManifest manifest) {
        CleanupRecovery recovery = manifest.cleanupRecovery();
        return recovery.canResume() && recovery.failures() == 0
                && CleanupRecovery.STAGE_DRAIN_IO.equals(recovery.stage())
                && CleanupRecovery.REASON_UNEXPECTED_FAILURE.equals(recovery.reason())
                && manifest.chunks().stream().anyMatch(chunk -> chunk.stagingStatus() == EvaluationManifest.StagingStatus.NONE)
                && manifest.chunks().stream().noneMatch(chunk -> chunk.stagingStatus() == EvaluationManifest.StagingStatus.VERIFIED);
    }

    private void tickSession(MinecraftServer server, EvaluationSavedData data, EvaluationSession session) {
        if (!session.factoryInstalled()
                && session.state() != EvaluationSession.State.PREPARED
                && session.state() != EvaluationSession.State.ROLLING_BACK
                && session.state() != EvaluationSession.State.CLEANING
                && evaluatorMissing(server, session)) {
            failSession(server, data, session,
                    "message.createcmpor.evaluation.evaluator_missing");
            return;
        }
        switch (session.state()) {
            case PREPARED -> rollback(server, data, session,
                    "message.createcmpor.evaluation.incomplete_transaction");
            case EVALUATOR_INSTALLED -> transition(data, session, EvaluationSession.State.EVICTING_PLAYERS);
            case EVICTING_PLAYERS -> tickPlayerEviction(server, data, session);
            case SAVING_SOURCE -> tickSaving(server, data, session);
            case WAITING_UNLOAD -> tickWaitingForUnload(server, data, session);
            case FROZEN, QUEUED, STAGING_SOURCE, STAGING_WRITTEN, STAGING_VERIFIED,
                    RAILWAY_TRANSFER, PUBLISHING, PUBLISHED,
                    PARALLEL_PREPARING, PARALLEL_PUBLISHING, PARALLEL_PUBLISHED,
                    PARALLEL_EVALUATING,
                    EVALUATING, EVALUATED, SOLIDIFYING, CLEANING ->
                    EvaluationCloneManager.INSTANCE.tick(server, data, session);
            case ROLLING_BACK -> rollback(server, data, session, session.rollbackMessageKey());
        }
    }

    private void tickPlayerEviction(MinecraftServer server, EvaluationSavedData data,
                                    EvaluationSession session) {
        RoomInstance room = CompactMachines.room(server, session.roomCode()).orElse(null);
        if (room == null) {
            rollback(server, data, session,
                    "message.createcmpor.evaluation.room_missing");
            return;
        }

        AABB bounds = room.boundaries().outerBounds();
        List<ServerPlayer> players = new ArrayList<>(room.level().getEntitiesOfClass(ServerPlayer.class, bounds));
        if (players.isEmpty()) {
            transition(data, session, EvaluationSession.State.SAVING_SOURCE);
            return;
        }

        for (ServerPlayer player : players) {
            requestRoomExit(player, session);
        }
        session.tickState();
        data.changed();
        if (session.stateTicks() >= PLAYER_EXIT_TIMEOUT_TICKS) {
            playersBeingEvicted.entrySet().removeIf(entry -> entry.getValue().sessionId().equals(session.id()));
            rollback(server, data, session,
                    "message.createcmpor.evaluation.players_remain");
        }
    }

    private void tickSaving(MinecraftServer server, EvaluationSavedData data, EvaluationSession session) {
        RoomInstance room = CompactMachines.room(server, session.roomCode()).orElse(null);
        if (room == null) {
            rollback(server, data, session,
                    "message.createcmpor.evaluation.room_missing");
            return;
        }
        // 源房间的 dirty chunk 会在 WAITING_UNLOAD 的正常卸载流程中逐区块提交到 vanilla IOWorker。
        // 这里不再调用 ServerLevel.save(true) 或等待全局 IO，避免把整维保存压在服务器 tick 上。
        transition(data, session, EvaluationSession.State.WAITING_UNLOAD);
    }

    private void tickWaitingForUnload(MinecraftServer server, EvaluationSavedData data,
                                      EvaluationSession session) {
        RoomInstance room = CompactMachines.room(server, session.roomCode()).orElse(null);
        if (room == null) {
            rollback(server, data, session,
                    "message.createcmpor.evaluation.room_missing");
            return;
        }
        List<ChunkPos> roomChunks = CompactMachines.roomChunks(session.roomCode()).stream().toList();

        // 冻结门控（0.4.28 统一口径）：判据是「源房间内容不在 level 里」，
        // 而不是「vanilla 卸载队列已排空」。
        // 关键事实：ChunkMap.scheduleUnload 把 holder 从 pendingUnloads 拿掉的唯一路径是
        // isReadyForSaving() 为真，而它挂在 saveSync 上；saveSync 的唯一写入者是
        // ChunkHolder.addSaveDependency，喂的是「升级到 FULL/BLOCK_TICKING/ENTITY_TICKING 的 future」
        // ——与磁盘 IO 无关。这些 future 的完成回调排在服务端主线程邮箱上，且 processUnloads 自身
        // 受 tick 时间预算限制 ⇒ 卡顿服上 pendingUnloads 会长时间非空，队列排空后自己消失。
        // 把 !pendingUnloads 当门控 ⇒ 房间几乎永远无法评估（实测 35/35 次失败全部因此）。
        // 详见 EvaluationStorageBridge.areChunksUnloadedForFreeze 的长注释。
        if (EvaluationStorageBridge.areChunksUnloadedForFreeze(room.level(), roomChunks)) {
            // 内存态已卸载 —— 但**这还不够**：该判据对「已落盘的区块」与「从未落盘的区块」
            // 给出相同答案。0.5.4 那 24/24 次「源区块记录缺失」全部发生在后者：
            // 房间新建 / 玩家反复进出后立即评估，区块要么从未进过内存，要么还滞留在
            // vanilla 卸载队列（卡顿服 processUnloads 拿不到时间预算），磁盘上根本没有。
            // 因此冻结前用只读探针确认「持久化存储里真的有这些区块」。
            if (!probeSourcePersisted(server, data, session, room, roomChunks)) {
                return;
            }
            if (EvaluationStorageBridge.hasChunkUnloadBacklog(room.level(), roomChunks)) {
                // 内容已卸载、只是 vanilla 收尾没跑完：不再阻塞冻结。
                // 这里刻意保持**单行**——卡顿服上每次评估都会走到，完整逐区块诊断会刷爆日志
                // （MC 日志是同步 IO，会反过来加重卡顿）。需要详情时把本行改成
                // EvaluationStorageBridge.sourceIdleDiagnostics(...) 即可（内含 holder 明细表）。
                CreateCMPOR.LOGGER.info("房间 {} 内容已卸载（仍有区块在 vanilla 卸载队列收尾，不阻塞冻结）：{}",
                        session.roomCode(),
                        EvaluationStorageBridge.describeUnloadBlocker(room.level(), roomChunks));
            }
            persistProbes.remove(session.id());
            transition(data, session, EvaluationSession.State.FROZEN);
            notifyOwner(server, session, Component.translatable("message.createcmpor.evaluation.frozen"));
            CreateCMPOR.LOGGER.info("房间 {} 已冻结，会话 {}", session.roomCode(), session.id());
            return;
        }

        session.tickState();
        data.changed();
        if (session.stateTicks() >= UNLOAD_TIMEOUT_TICKS) {
            // A：按"实际卡住的子条件"给出准确原因（旧文案一律说"被外部票据加载"，
            // 与诊断里 tickets=[] 的事实矛盾，误导排查方向）。注意：0.3.48 只改了日志文案，
            // 玩家侧 lang 的 unload_timeout 直到 0.3.51 才对齐——两处都要改，缺一则继续误导。
            CreateCMPOR.LOGGER.warn("评估会话 {} 等待源房间 {} 卸载超时（{}）。诊断：\n{}",
                    session.id(), session.roomCode(),
                    EvaluationStorageBridge.describeUnloadBlocker(room.level(), roomChunks),
                    EvaluationStorageBridge.sourceIdleDiagnostics(room.level(), roomChunks));
            rollback(server, data, session,
                    "message.createcmpor.evaluation.unload_timeout");
        }
    }

    /**
     * 冻结前的落盘存在性门控。
     *
     * <p>返回 {@code true} 表示「磁盘上确认有全部源区块，可以继续冻结」；返回 {@code false}
     * 表示本 tick 不能冻结（探测在途或已回滚），调用方必须直接 return。</p>
     *
     * <p>只在「内存态已卸载」之后调用。判定路线：
     * <ol>
     *   <li>全部区块都在持久化存储里 ⇒ 放行（正常路径，行为与 0.5.5 完全一致）；</li>
     *   <li>有区块缺失 ⇒ 记录证据并等 vanilla 把它们落盘（不主动 save，避免把整维 IO
     *       压在 tick 上）。下一 tick 重新探测——玩家刚离开房间时区块往往还在
     *       {@code pendingUnloads} 里，给它几个 tick 通常就落了；</li>
     *   <li>超时仍未落盘 ⇒ 以 {@code source_not_persisted} 回滚，日志给出逐区块证据
     *       （内存态 + pendingUnload + 票据），把「从未加载过」与「加载了没落盘」分开。</li>
     * </ol>
     */
    private boolean probeSourcePersisted(MinecraftServer server, EvaluationSavedData data,
                                         EvaluationSession session, RoomInstance room,
                                         List<ChunkPos> roomChunks) {
        CompletableFuture<EvaluationStorageBridge.PersistProbeReport> probe = persistProbes.get(session.id());
        if (probe == null) {
            probe = EvaluationStorageBridge.probePersistedAll(room.level(), roomChunks);
            persistProbes.put(session.id(), probe);
        }
        if (!probe.isDone()) {
            // 探测走维度自己的 IOWorker，不阻塞 tick。此时**不能**推进状态——
            // 否则会在「还没确认落盘」的情况下冻结，正是 0.5.4 的失败模式。
            session.tickState();
            data.changed();
            return false;
        }

        EvaluationStorageBridge.PersistProbeReport report;
        try {
            report = probe.join();
        } catch (CompletionException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            // 探测本身出错（IO 异常等）不应成为新的失败源：退回到原有行为放行，
            // 只记日志。真正的缺块仍会在克隆阶段以原有签名暴露。
            persistProbes.remove(session.id());
            CreateCMPOR.LOGGER.warn("评估会话 {} 的源区块落盘探测失败，按原逻辑继续：{}",
                    session.id(), exception.getCause() == null ? exception : exception.getCause());
            return true;
        }

        if (report.allPersisted()) {
            persistProbes.remove(session.id());
            return true;
        }

        // 有区块在磁盘上找不到。先不急着失败——它们可能只是还没被 vanilla 落盘。
        // 用一个更宽松的节奏重新探测（每 20 tick 一次），避免每 tick 都发起一轮 IO。
        if (session.stateTicks() < PERSIST_PROBE_TIMEOUT_TICKS) {
            if (session.stateTicks() % 20 == 0) {
                CreateCMPOR.LOGGER.info(
                        "评估会话 {} 等待源房间 {} 落盘：{}/{} 个区块在持久化存储中暂不可见，继续等待",
                        session.id(), session.roomCode(),
                        report.missing().size(), roomChunks.size());
            }
            session.tickState();
            data.changed();
            if (session.stateTicks() % 20 == 0) {
                // 每 20 tick 重发一次探测（消费掉上一轮结果）。
                persistProbes.remove(session.id());
            }
            return false;
        }

        CreateCMPOR.LOGGER.error(
                "评估会话 {} 等待源房间 {} 落盘超时（{} tick）：{}/{} 个区块在持久化存储中不存在。\n"
                        + "逐区块证据（visible/updating/chunkNow/entities/pendingUnload/ticketed）：\n{}"
                        + "判读：pendingUnload=true ⇒ 区块加载过、vanilla 卸载流程尚未落盘；"
                        + "全部为 false ⇒ 该区块从未被加载/保存过。",
                session.id(), session.roomCode(), PERSIST_PROBE_TIMEOUT_TICKS,
                report.missing().size(), roomChunks.size(),
                report.describeMissing());
        persistProbes.remove(session.id());
        rollback(server, data, session,
                "message.createcmpor.evaluation.source_not_persisted");
        return false;
    }

    private static void installEvaluator(ServerLevel level, EvaluationSession session) {
        BlockPos pos = session.machinePos().pos();
        if (!level.setBlock(pos, ModBlocks.EVALUATOR.get().defaultBlockState(), Block.UPDATE_ALL)) {
            throw new IllegalStateException("无法替换原 CompactMachines 机器");
        }
        if (!(level.getBlockEntity(pos) instanceof EvaluatorBlockEntity evaluator)) {
            throw new IllegalStateException("评估方块实体未创建");
        }
        evaluator.initialize(session.id(), session.owner(),
                session.roomCode(), session.originalState(), session.originalBlockEntityNbt());
    }

    private boolean evaluatorMissing(MinecraftServer server, EvaluationSession session) {
        ServerLevel machineLevel = server.getLevel(session.machinePos().dimension());
        if (machineLevel == null || !machineLevel.isLoaded(session.machinePos().pos())) {
            return false;
        }
        if (!machineLevel.getBlockState(session.machinePos().pos()).is(ModBlocks.EVALUATOR.get())) {
            return true;
        }
        if (!(machineLevel.getBlockEntity(session.machinePos().pos()) instanceof EvaluatorBlockEntity evaluator)) {
            return true;
        }
        return !session.id().equals(evaluator.getSessionId())
                || !session.owner().equals(evaluator.getOwnerId())
                || !session.roomCode().equals(evaluator.getRoomCode())
                || evaluator.getOriginalMachineState() == null
                || evaluator.getSavedOriginalNbt() == null;
    }

    public void requestRoomExit(ServerPlayer player, EvaluationSession session) {
        int currentTick = player.server.getTickCount();
        EvictionAttempt current = playersBeingEvicted.get(player.getUUID());
        if (current != null) {
            if (current.sessionId().equals(session.id())
                    && currentTick - current.startedTick() >= PLAYER_EXIT_FALLBACK_TICKS) {
                playersBeingEvicted.remove(player.getUUID());
                moveToOverworldSpawn(player);
                player.displayClientMessage(
                        Component.translatable("message.createcmpor.evaluation.room_exiled"), false);
            }
            return;
        }

        playersBeingEvicted.put(player.getUUID(), new EvictionAttempt(session.id(), currentTick));
        RoomHelper.teleportPlayerOutOfRoom(player).whenComplete((result, error) ->
                player.server.tell(new net.minecraft.server.TickTask(player.server.getTickCount(), () -> {
                    VirtualMachineErrors.rethrowIfPresent(error);
                    playersBeingEvicted.remove(player.getUUID(), new EvictionAttempt(session.id(), currentTick));
                    boolean sessionStillActive = EvaluationSavedData.get(player.server)
                            .sessionByRoom(session.roomCode())
                            .map(active -> active.id().equals(session.id()))
                            .orElse(false);
                    if (sessionStillActive && (error != null || result == null || !result.successful())) {
                        moveToOverworldSpawn(player);
                    }
                    if (sessionStillActive) {
                        player.displayClientMessage(
                                Component.translatable("message.createcmpor.evaluation.room_exiled"), false);
                    }
                })));
    }

    private static boolean restoreOrphanEvaluator(ServerLevel level, EvaluatorBlockEntity evaluator) {
        if (evaluator.getOriginalMachineState() == null || evaluator.getSavedOriginalNbt() == null) {
            return false;
        }
        try {
            BlockPos pos = evaluator.getBlockPos();
            BlockState originalState = NbtUtils.readBlockState(
                    level.registryAccess().lookupOrThrow(Registries.BLOCK),
                    evaluator.getOriginalMachineState());
            BlockEntity restored = BlockEntity.loadStatic(
                    pos, originalState, evaluator.getSavedOriginalNbt(), level.registryAccess());
            if (restored == null) {
                return false;
            }
            level.setBlock(pos, originalState, Block.UPDATE_ALL);
            level.setBlockEntity(restored);
            restored.setChanged();
            return true;
        } catch (RuntimeException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            CreateCMPOR.LOGGER.error("无法从孤立 Evaluator 镜像恢复原机器", exception);
            return false;
        }
    }

    /**
     * 回滚：恢复原机器并结束会话。
     *
     * <p><b>原因必须以「消息键」传入并立即落到会话上</b>：回滚天然跨 tick
     * （{@link #restoreMachine} 之后还要异步等区块存档落地），首 tick 只会把状态推到
     * {@code ROLLING_BACK}，下一 tick 由
     * {@code case ROLLING_BACK -> rollback(..., session.rollbackMessageKey())} 重新进入。
     * 若此处不持久化，补通知时只能拿到会话里的默认键 {@code runtime_failed}，
     * 玩家看到的将是一句与真实原因无关的"冻结失败"（实机证据：18 次"源房间卸载超时"
     * 全部被误报成 runtime_failed，排查方向被带偏）。</p>
     */
    private void rollback(MinecraftServer server, EvaluationSavedData data, EvaluationSession session,
                          String messageKey) {
        if (!messageKey.equals(session.rollbackMessageKey())) {
            session.setRollbackMessageKey(messageKey);
            data.changed();
        }
        playersBeingEvicted.entrySet().removeIf(entry -> entry.getValue().sessionId().equals(session.id()));
        if (session.hasPhase4Manifest()) {
            EvaluationManifest manifest = session.manifest();
            if (manifest.targetWriteIntent() || manifest.ticketsAdded() || manifest.targetReady()
                    || session.state() != EvaluationSession.State.ROLLING_BACK) {
                EvaluationCloneManager.INSTANCE.requestCleanup(
                        server, data, session, session.rollbackMessageKey());
                return;
            }
        }
        if (session.state() != EvaluationSession.State.ROLLING_BACK) {
            session.setState(EvaluationSession.State.ROLLING_BACK);
            data.changed();
        } else if (session.stateTicks() > 0 && session.stateTicks() < 100) {
            session.tickState();
            data.changed();
            return;
        } else if (session.stateTicks() >= 100) {
            session.resetStateTicks();
        }
        ServerLevel machineLevel = server.getLevel(session.machinePos().dimension());
        if (machineLevel == null) {
            CreateCMPOR.LOGGER.error("无法恢复会话 {}：机器维度 {} 未加载",
                    session.id(), session.machinePos().dimension().location());
            return;
        }
        CompletableFuture<Void> restoreWrite = rollbackWrites.get(session.id());
        if (restoreWrite == null) {
            try {
                restoreMachine(machineLevel, session);
                restoreWrite = EvaluationStorageBridge.saveLoadedChunk(
                        machineLevel, new ChunkPos(session.machinePos().pos()));
                rollbackWrites.put(session.id(), restoreWrite);
            } catch (RuntimeException exception) {
                VirtualMachineErrors.rethrowIfPresent(exception);
                EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
                CreateCMPOR.LOGGER.error("恢复会话 {} 的原机器失败，将在下一 tick 重试", session.id(), exception);
                session.tickState();
                data.changed();
                return;
            }
            return;
        }
        if (!restoreWrite.isDone()) {
            session.tickState();
            data.changed();
            return;
        }
        try {
            restoreWrite.join();
        } catch (CompletionException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            rollbackWrites.remove(session.id());
            CreateCMPOR.LOGGER.error("保存会话 {} 的还原结果失败，将重试", session.id(), exception.getCause());
            session.tickState();
            data.changed();
            return;
        }

        // 0.5.9 耐久制：不再有「退还启动棒」这一步 —— 棒子从未离开玩家背包，
        // 因此下线 / 背包满 / 崩服 / 孤立方块恢复这些失败路径一并消失。
        // 会话结束：把仍在其副本 footprint 内的观察者与无主占用者送出。
        EvaluationObservationManager.exitPlayersFromSessionCopies(
                server, session, "message.createcmpor.observation.finished");
        removeAfterCriticalCommit(server, data, session);
        rollbackWrites.remove(session.id());
        persistProbes.remove(session.id());
        Component reason = rollbackReason(session);
        notifyOwner(server, session, reason);
        CreateCMPOR.LOGGER.warn("评估会话 {} 已回滚：{}", session.id(), reason.getString());
    }

    /**
     * 渲染回滚原因文案。
     *
     * <p>键存放在会话上（跨 tick / 跨重启），需要参数的原因只有 {@code room_missing}，
     * 且其参数恒为会话自己的 roomCode —— 因此"立即通知"与"下一 tick 补通知"
     * 渲染出的是同一句话。</p>
     */
    private static Component rollbackReason(EvaluationSession session) {
        if ("message.createcmpor.evaluation.room_missing".equals(session.rollbackMessageKey())) {
            return Component.translatable(session.rollbackMessageKey(), session.roomCode());
        }
        return Component.translatable(session.rollbackMessageKey());
    }

    private static void restoreMachine(ServerLevel level, EvaluationSession session) {
        BlockPos pos = session.machinePos().pos();
        BlockState current = level.getBlockState(pos);
        if (!current.equals(session.originalState())) {
            level.setBlock(pos, session.originalState(), Block.UPDATE_ALL);
        }
        BlockEntity restored = BlockEntity.loadStatic(
                pos, session.originalState(), session.originalBlockEntityNbt(), level.registryAccess());
        if (restored == null) {
            throw new IllegalStateException("无法从持久化 NBT 恢复 CompactMachines 机器");
        }
        level.setBlockEntity(restored);
        restored.setChanged();
        level.sendBlockUpdated(pos, session.originalState(), session.originalState(), Block.UPDATE_ALL);
    }

    void markEvaluatorPhase4(MinecraftServer server, EvaluationSession session) {
        ServerLevel machineLevel = server.getLevel(session.machinePos().dimension());
        if (machineLevel == null
                || !(machineLevel.getBlockEntity(session.machinePos().pos()) instanceof EvaluatorBlockEntity evaluator)
                || !session.id().equals(evaluator.getSessionId())) {
            throw new IllegalStateException("无法在 EvaluatorBlockEntity 上登记 Phase 4 清理责任");
        }
        // critical journal 已在进入 Phase 4 前同步写入；Evaluator 只需标脏，
        // 不再在 ServerTick 中执行整维 save/IO wait。
        evaluator.markPhase4CleanupRequired();
    }

    private void failSession(MinecraftServer server, EvaluationSavedData data,
                             EvaluationSession session, String messageKey) {
        session.setRollbackMessageKey(messageKey);
        if (session.hasPhase4Manifest()) {
            EvaluationCloneManager.INSTANCE.requestCleanup(server, data, session, messageKey);
        } else {
            rollback(server, data, session, messageKey);
        }
    }

    private static void transition(EvaluationSavedData data, EvaluationSession session,
                                   EvaluationSession.State state) {
        session.setState(state);
        data.changed();
    }

    public static void moveToOverworldSpawn(ServerPlayer player) {
        ServerLevel overworld = player.server.overworld();
        BlockPos spawn = overworld.getSharedSpawnPos();
        player.teleportTo(overworld, spawn.getX() + 0.5, spawn.getY() + 1.0, spawn.getZ() + 0.5,
                overworld.getSharedSpawnAngle(), 0.0F);
    }

    private static void notifyOwner(MinecraftServer server, EvaluationSession session, Component message) {
        ServerPlayer owner = server.getPlayerList().getPlayer(session.owner());
        if (owner != null) {
            owner.displayClientMessage(message, false);
        }
    }

    private static void flushTransactions(MinecraftServer server) {
        // NeoForge 异步保存 SavedData；责任放行使用 critical journal，不等待全局 IOWorker。
        server.overworld().getDataStorage().save();
    }

    boolean isJournalFenced(MinecraftServer server) {
        return persistenceServer == server && journalFenced;
    }

    private static Component journalUnavailableMessage() {
        return Component.literal("评估关键记录暂不可用，已保留会话并暂停评估，请等待持久化恢复");
    }

    private void fenceCriticalJournal(MinecraftServer server,
                                      EvaluationCriticalJournal.PersistenceException exception) {
        VirtualMachineErrors.rethrowIfPresent(exception);
        if (persistenceServer != server) {
            readRecoveryPending = false;
        }
        persistenceServer = server;
        journalFenced = true;
        readRecoveryPending |= exception.requiresReadRecovery();
        journalRetryTicks = JOURNAL_RETRY_TICKS;
        CreateCMPOR.LOGGER.error("评估关键 journal 不可用，暂停推进和责任释放，{} tick 后重试（readRecovery={}）",
                JOURNAL_RETRY_TICKS, readRecoveryPending, exception);
    }

    private void retryCriticalJournal(MinecraftServer server) {
        try {
            EvaluationSavedData data = EvaluationSavedData.get(server);
            if (readRecoveryPending) {
                if (hasPendingManagerIo() || data.sessions().stream()
                        .anyMatch(EvaluationCloneManager.INSTANCE::hasPendingCleanupIo)) {
                    journalRetryTicks = JOURNAL_RETRY_TICKS;
                    return;
                }
                // Clone startup reads/reconciles before any critical write. A failed read keeps its file untouched.
                EvaluationCloneManager.INSTANCE.onServerStarted(server, data);
                readRecoveryPending = false;
                playersBeingEvicted.clear();
                rollbackWrites.clear();
                persistProbes.clear();
                recoverNonCriticalSessions(server, data);
            } else {
                EvaluationCloneManager.syncCritical(server, data);
            }
            journalFenced = false;
            journalRetryTicks = 0;
            CreateCMPOR.LOGGER.info("评估关键 journal 已恢复，下一服务端 tick 继续评估");
        } catch (RuntimeException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.PersistenceException persistence =
                    EvaluationCriticalJournal.persistenceFailure(exception);
            if (persistence == null) {
                persistence = readRecoveryPending
                        ? EvaluationCriticalJournal.readFailure(server, "关键 journal 启动恢复失败", exception)
                        : EvaluationCriticalJournal.writeFailure("关键 journal 重试失败", exception);
            }
            fenceCriticalJournal(server, persistence);
        }
    }

    private void observePendingFatalErrors() {
        EvaluationCloneManager.INSTANCE.observePendingFatalErrors();
        // Do not return at a pending field: a later, settled sibling can already contain a fatal error.
        rollbackWrites.values().forEach(EvaluationManager::observeSettledFatal);
        persistProbes.values().forEach(EvaluationManager::observeSettledFatal);
    }

    private static void observeSettledFatal(CompletableFuture<?> future) {
        if (future == null || !future.isDone()) {
            return;
        }
        try {
            future.join();
        } catch (RuntimeException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            // An ordinary result is still owned by its normal state-machine consumer.
        }
    }

    private boolean hasPendingManagerIo() {
        return rollbackWrites.values().stream().anyMatch(future -> !future.isDone() || future.isCancelled())
                || persistProbes.values().stream().anyMatch(future -> !future.isDone() || future.isCancelled());
    }

    public static CleanupResumeResult resumeCleanup(MinecraftServer server, UUID sessionId) {
        EvaluationManager manager = INSTANCE;
        manager.observePendingFatalErrors();
        if (manager.isJournalFenced(server)) {
            return new CleanupResumeResult(0, "journal_unavailable");
        }
        EvaluationSavedData data = EvaluationSavedData.get(server);
        EvaluationSession session = data.session(sessionId).orElse(null);
        if (session == null) {
            return new CleanupResumeResult(0, "not_found");
        }
        if (session.state() != EvaluationSession.State.CLEANING) {
            return new CleanupResumeResult(0, "not_cleaning");
        }
        if (session.manifest() == null) {
            return new CleanupResumeResult(0, "invalid_state");
        }
        List<EvaluationManifest> targets = new ArrayList<>();
        if (session.hasParallelBranches()) {
            // A blocked shared staging dependency remains addressable while its branches still exist.
            if (session.manifest().cleanupRecovery().blocked()) {
                targets.add(session.manifest());
            }
            for (EvaluationBranch branch : session.parallelBranches()) {
                if (branch.targetCleaned()) {
                    continue;
                }
                if (branch.manifest() == null) {
                    return new CleanupResumeResult(0, "invalid_state");
                }
                targets.add(branch.manifest());
            }
        } else {
            targets.add(session.manifest());
        }
        List<CleanupResumeChange> changes = new ArrayList<>();
        for (EvaluationManifest target : targets) {
            CleanupRecovery original = target.cleanupRecovery();
            if (!original.blocked()) {
                continue;
            }
            if (!original.canResume()) {
                return new CleanupResumeResult(0, "invalid_state");
            }
            CleanupRecovery proposal = original.copy();
            if (!proposal.resume()) {
                return new CleanupResumeResult(0, "invalid_state");
            }
            changes.add(new CleanupResumeChange(target, original, proposal));
        }
        if (changes.isEmpty()) {
            return new CleanupResumeResult(0, "no_blocked_targets");
        }
        if (EvaluationCloneManager.INSTANCE.hasPendingCleanupIo(session)
                || pendingOrCancelled(manager.rollbackWrites.get(session.id()))
                || pendingOrCancelled(manager.persistProbes.get(session.id()))) {
            return new CleanupResumeResult(0, "pending_io");
        }
        for (CleanupResumeChange change : changes) {
            change.manifest().cleanupRecovery(change.proposal());
        }
        data.changed();
        try {
            // One critical snapshot for the entire proposal, with no cleanup IO between proposal and commit.
            EvaluationCloneManager.syncCritical(server, data);
            return new CleanupResumeResult(changes.size(), "resumed");
        } catch (RuntimeException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            for (CleanupResumeChange change : changes) {
                change.manifest().cleanupRecovery(change.original());
            }
            data.changed();
            EvaluationCriticalJournal.PersistenceException persistence =
                    EvaluationCriticalJournal.persistenceFailure(exception);
            if (persistence == null) {
                persistence = EvaluationCriticalJournal.writeFailure("无法提交清理预算恢复", exception);
            }
            manager.fenceCriticalJournal(server, persistence);
            return new CleanupResumeResult(0, "persistence_failed");
        }
    }

    private static boolean pendingOrCancelled(CompletableFuture<?> future) {
        return future != null && (!future.isDone() || future.isCancelled());
    }

    /** The journal commits first; until then the original session continuously holds the room lock. */
    static void removeAfterCriticalCommit(MinecraftServer server, EvaluationSavedData data,
                                          EvaluationSession session) {
        EvaluationCriticalJournal.commitExcludingSession(server, data, session.id());
        try {
            data.remove(session.id());
            flushTransactions(server);
        } catch (RuntimeException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            data.put(session);
            throw EvaluationCriticalJournal.writeFailure("无法完成会话责任移除", exception);
        }
    }

    public record CleanupResumeResult(int resumed, String reason) {
    }

    private record CleanupResumeChange(EvaluationManifest manifest, CleanupRecovery original,
                                       CleanupRecovery proposal) {
    }

    public record StartResult(boolean successful, EvaluationSession session, Component message) {
        private static StartResult success(EvaluationSession session) {
            return new StartResult(true, session,
                    Component.translatable("message.createcmpor.evaluation.started"));
        }

        private static StartResult solidified() {
            return new StartResult(true, null,
                    Component.translatable("message.createcmpor.factory.installed_without_evaluation"));
        }

        private static StartResult failure(Component message) {
            return new StartResult(false, null, message);
        }
    }

    private record EvictionAttempt(UUID sessionId, int startedTick) {
    }
}