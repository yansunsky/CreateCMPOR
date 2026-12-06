package com.yansunsky.createcmpor.evaluation;

import com.yansunsky.createcmpor.util.VirtualMachineErrors;

import com.yansunsky.createcmpor.Config;
import com.yansunsky.createcmpor.CreateCMPOR;
import com.yansunsky.createcmpor.block.FactoryBlock;
import com.yansunsky.createcmpor.block.FactoryBlockEntity;
import com.yansunsky.createcmpor.init.ModBlocks;
import com.yansunsky.createcmpor.preview.PreviewCapture;
import com.yansunsky.createcmpor.preview.PreviewSnapshot;
import com.yansunsky.createcmpor.stress.StressProfile;
import dev.compactmods.machines.api.CompactMachines;
import dev.compactmods.machines.api.room.RoomInstance;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.ChunkStorage;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** 编排 Phase 4 的冷拷贝、发布、ticket 和 cleanup-first 恢复。 */
public final class EvaluationCloneManager {
    public static final EvaluationCloneManager INSTANCE = new EvaluationCloneManager();

    private final Map<UUID, RuntimeState> runtimes = new HashMap<>();
    // Survives closeRuntime on cleanup retries; contains no world objects or futures.
    private final Map<UUID, CleanupProgress> cleanupProgress = new HashMap<>();
    @Nullable
    private UUID publishingSession;
    /** 已提示过"源区块复载但按配置继续"的会话（避免逐 tick 刷屏）。 */
    private final Set<UUID> sourceReloadForcedWarned = new HashSet<>();
    private int maxConcurrentEvaluations = Config.MAX_CONCURRENT_EVALUATIONS.get();

    private EvaluationCloneManager() {
    }

    void onServerStarted(MinecraftServer server, EvaluationSavedData data) {
        closeAllRuntimes();
        publishingSession = null;
        maxConcurrentEvaluations = Config.MAX_CONCURRENT_EVALUATIONS.get();
        EvaluationCriticalJournal.recover(server, data);
        for (EvaluationSession session : data.criticalSessions()) {
            session.setRollbackMessageKey("message.createcmpor.evaluation.recovered_after_restart");
            EvaluationObservationManager.exitPlayersFromSessionCopies(
                    server, session, "message.createcmpor.observation.finished");
            session.setState(EvaluationSession.State.CLEANING);
            data.changed();
        }
        syncCriticalState(server, data);
    }

    void tick(MinecraftServer server, EvaluationSavedData data, EvaluationSession session) {
        observePendingFatalErrors();
        try {
            switch (session.state()) {
                case FROZEN -> tickFrozen(server, data, session);
                case QUEUED -> tickQueued(server, data, session);
                case STAGING_SOURCE -> tickStagingSource(server, data, session);
                case STAGING_WRITTEN -> tickStagingWritten(server, data, session);
                case STAGING_VERIFIED -> tickStagingVerified(server, data, session);
                case RAILWAY_TRANSFER -> tickRailwayTransfer(server, data, session);
                case PUBLISHING -> tickPublishing(server, data, session);
                case PUBLISHED -> tickPublished(server, data, session);
                case PARALLEL_PREPARING -> tickParallelPreparing(server, data, session);
                case PARALLEL_PUBLISHING -> tickParallelPublishing(server, data, session);
                case PARALLEL_PUBLISHED -> tickParallelPublished(server, data, session);
                case PARALLEL_EVALUATING -> EvaluationScheduler.tickParallel(server, data, session);
                case EVALUATING -> EvaluationScheduler.tick(server, data, session);
                case EVALUATED -> {
                    // Phase 7 固化接管前保持等待（正常不会停留此状态）
                }
                case SOLIDIFYING -> tickSolidifying(server, data, session);
                case CLEANING -> {
                    try {
                        tickCleaning(server, data, session);
                    } catch (RuntimeException exception) {
                        VirtualMachineErrors.rethrowIfPresent(exception);
                        EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
                        reportCleanup(server, session);
                        throw exception;
                    }
                    reportCleanup(server, session);
                }
                default -> throw new IllegalStateException("非 Phase 4 状态进入克隆管理器：" + session.state());
            }
        } catch (EvaluationStorageBridge.UnsupportedContentException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            requestCleanup(server, data, session, exception.messageKey());
        } catch (TargetConflictException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            CreateCMPOR.LOGGER.warn("评估会话 {} 目标冲突：{}", session.id(), exception.getMessage());
            // 目标冲突取消：标记强制清理目标区域（eval_world 无法进入，残留必是评估残留）
            session.markCleanTargetOnCancel();
            requestCleanup(server, data, session, "message.createcmpor.evaluation.target_conflict");
        } catch (CompletionException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            Throwable cause = exception.getCause() == null ? exception : exception.getCause();
            if (cause instanceof EvaluationStorageBridge.UnsupportedContentException unsupported) {
                requestCleanup(server, data, session, unsupported.messageKey());
                return;
            }
            if (cause instanceof TargetConflictException conflict) {
                CreateCMPOR.LOGGER.warn("评估会话 {} 目标冲突：{}", session.id(), conflict.getMessage());
                // 目标冲突取消：标记强制清理目标区域（eval_world 无法进入，残留必是评估残留）
                session.markCleanTargetOnCancel();
                requestCleanup(server, data, session, "message.createcmpor.evaluation.target_conflict");
                return;
            }
            CreateCMPOR.LOGGER.error("评估会话 {} 的区块 IO 失败", session.id(), cause);
            requestCleanup(server, data, session, "message.createcmpor.evaluation.clone_failed");
        } catch (RuntimeException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            CreateCMPOR.LOGGER.error("评估会话 {} 的 Phase 4 状态机失败", session.id(), exception);
            requestCleanup(server, data, session, "message.createcmpor.evaluation.clone_failed");
        }
    }

    void requestCleanup(MinecraftServer server, EvaluationSavedData data, EvaluationSession session,
                        String messageKey) {
        if (EvaluationManager.INSTANCE.isJournalFenced(server)
                || session.state() == EvaluationSession.State.CLEANING) {
            return;
        }
        sourceReloadForcedWarned.remove(session.id());
        session.setRollbackMessageKey(messageKey);
        // Failure cleanup is not a normal branch transition. Retain every in-flight owner/token.
        session.clearBranchTransitionPending();
        markCleanupDrain(session.id());
        for (EvaluationBranch branch : session.parallelBranches()) {
            markCleanupDrain(branch.branchId());
        }
        if (!session.hasPhase4Manifest()) {
            session.setState(EvaluationSession.State.ROLLING_BACK);
            data.changed();
            return;
        }
        EvaluationObservationManager.exitPlayersFromSessionCopies(
                server, session, "message.createcmpor.observation.finished");
        session.setState(EvaluationSession.State.CLEANING);
        data.changed();
        syncCriticalState(server, data);
    }

    void afterSessionRemoved(MinecraftServer server, EvaluationSavedData data) {
        cleanupProgress.values().removeIf(progress -> data.sessions().stream()
                .noneMatch(session -> session.id().equals(progress.sessionId())));
    }

    private void tickFrozen(MinecraftServer server, EvaluationSavedData data, EvaluationSession session) {
        RoomInstance room = CompactMachines.room(server, session.roomCode()).orElse(null);
        ServerLevel target = server.getLevel(CreateCMPOR.EVAL_WORLD);
        if (room == null || target == null) {
            requestCleanup(server, data, session, "message.createcmpor.evaluation.dimension_missing");
            return;
        }
        List<ChunkPos> chunks = CompactMachines.roomChunks(session.roomCode()).stream().toList();
        if (chunks.isEmpty()) {
            CreateCMPOR.LOGGER.warn("评估会话 {} 源房间 {} 区块集合为空，无法克隆", session.id(), session.roomCode());
            requestCleanup(server, data, session, "message.createcmpor.evaluation.source_not_idle");
            return;
        }
        // 与 WAITING_UNLOAD 同一判据（0.4.28 统一）。旧实现这里用「严格 idle（要求 pendingUnloads 为空）」，
        // 而上一状态刚按「卡死豁免」放行，于是 16~52ms 内必然自相矛盾地判未卸载并回滚 —— 实测 35/35 次失败
        // 全是这个形状（"已冻结（卡死豁免）" 紧接 "阶段 FROZEN：源房间 ... 区块未保持卸载"）。
        if (!EvaluationStorageBridge.areChunksUnloadedForFreeze(room.level(), chunks)) {
            logSourceNotIdle(server, session, room.level(), chunks, "FROZEN");
            if (!Config.CONTINUE_ON_SOURCE_RELOADED.get()) {
                requestCleanup(server, data, session, "message.createcmpor.evaluation.source_not_idle");
                return;
            }
            warnSourceReloadForced(server, session);
        } else if (EvaluationStorageBridge.hasChunkUnloadBacklog(room.level(), chunks)) {
            // 内容已卸载，只是 vanilla 卸载收尾滞后：放行。单行日志（理由见 EvaluationManager 同处注释）。
            CreateCMPOR.LOGGER.info("评估会话 {} 源房间 {} 内容已卸载（仍有区块在 vanilla 卸载队列收尾，不阻塞克隆）：{}",
                    session.id(), session.roomCode(),
                    EvaluationStorageBridge.describeUnloadBlocker(room.level(), chunks));
        }
        EvaluationManifest manifest = EvaluationManifest.create(session.id(), session.roomCode(),
                room.levelKey(), target.dimension(), room.level().getGameTime(), chunks,
                room.boundaries().outerBounds());
        manifest.validate();
        session.setManifest(manifest);
        session.setState(EvaluationSession.State.QUEUED);
        data.changed();
        syncCriticalState(server, data);
        EvaluationManager.INSTANCE.markEvaluatorPhase4(server, session);
        notifyOwner(server, session, Component.translatable("message.createcmpor.evaluation.queued"));
    }

    public int maxConcurrentEvaluations() {
        return maxConcurrentEvaluations;
    }

    public boolean setMaxConcurrentEvaluations(int value) {
        if (value < 1 || value > 16) {
            return false;
        }
        maxConcurrentEvaluations = value;
        CreateCMPOR.LOGGER.info("并发评估上限已改为 {}", value);
        return true;
    }

    private void tickQueued(MinecraftServer server, EvaluationSavedData data, EvaluationSession session) {
        if (!isQueueHead(data, session) || activeCount(data) >= maxConcurrentEvaluations) {
            return;
        }
        session.setState(EvaluationSession.State.STAGING_SOURCE);
        data.changed();
        syncCriticalState(server, data);
        notifyOwner(server, session, Component.translatable("message.createcmpor.evaluation.cloning"));
        CreateCMPOR.LOGGER.info("评估会话 {} 开始克隆房间 {}，共 {} 个区块（活动克隆 {} 个）",
                session.id(), session.roomCode(), session.manifest().chunks().size(), activeCount(data));
    }

    private void tickStagingSource(MinecraftServer server, EvaluationSavedData data,
                                   EvaluationSession session) {
        EvaluationManifest manifest = requireManifest(session);
        RoomInstance room = requireRoom(server, session);
        if (!sameRoomChunks(session, manifest)) {
            requestCleanup(server, data, session, "message.createcmpor.evaluation.source_not_idle");
            return;
        }
        List<ChunkPos> stagingChunks = manifest.chunks().stream()
                .map(EvaluationManifest.ChunkRecord::chunkPos).toList();
        // 与 tickFrozen 同一判据（0.4.28 统一）；此处是"克隆期间源区块是否被复载"的最后一道复检。
        if (!EvaluationStorageBridge.areChunksUnloadedForFreeze(room.level(), stagingChunks)) {
            logSourceNotIdle(server, session, room.level(), stagingChunks, "STAGING_SOURCE");
            if (!Config.CONTINUE_ON_SOURCE_RELOADED.get()) {
                requestCleanup(server, data, session, "message.createcmpor.evaluation.source_not_idle");
                return;
            }
            warnSourceReloadForced(server, session);
        }

        RuntimeState runtime = runtime(server, session);
        EvaluationManifest.ChunkRecord pending = manifest.chunks().stream()
                .filter(chunk -> chunk.stagingStatus() == EvaluationManifest.StagingStatus.NONE)
                .findFirst().orElse(null);
        if (pending == null) {
            // 全部 chunk 源读取完成：全房间实体检查（跨 chunk 引用需要全局 UUID 集合）
            EvaluationEntityInspector.AllChunksResult entities =
                    EvaluationEntityInspector.inspectAll(runtime.sourceEntities);
            runtime.rewrittenEntities = entities.rewrittenByChunk();
            manifest.setEntityCount(entities.totalEntities());
            // 实体侧的精妙背包（掉落物/contraption 携带物）同样改写 UUID。
            // 区块侧改写已在异步 inspectSource 完成；此处位于服务端线程且全部区块 future 已 join。
            for (List<CompoundTag> chunkEntities : runtime.rewrittenEntities.values()) {
                for (CompoundTag entity : chunkEntities) {
                    com.yansunsky.createcmpor.compat.inventory.SophisticatedBackpackIsolation
                            .rewriteUuids(entity, runtime.backpackUuids);
                }
            }
            // 精妙背包隔离收尾：为每个新 UUID 深拷贝源内容（含嵌套背包），并落到 manifest 持久化。
            // 必须在服务端线程（BackpackStorage 是 SavedData）；反射不可用时失败关闭——
            // 宁可取消评估，也不能让副本继续与源房间共用全局存储（那正是本次要修的复制漏洞）。
            if (!runtime.backpackUuids.isEmpty()) {
                if (!com.yansunsky.createcmpor.compat.inventory.SophisticatedBackpackIsolation
                        .copyContents(runtime.backpackUuids)) {
                    CreateCMPOR.LOGGER.error("评估会话 {} 精妙背包隔离失败（BackpackStorage 不可访问），"
                            + "已安全取消评估", session.id());
                    requestCleanup(server, data, session, "message.createcmpor.evaluation.backpack_isolation_failed");
                    return;
                }
                manifest.backpackUuids().putAll(runtime.backpackUuids);
                CreateCMPOR.LOGGER.info("评估会话 {} 精妙背包存储已隔离：{} 个 UUID 重映射并深拷贝副本内容",
                        session.id(), runtime.backpackUuids.size());
            }
            String fallbackReason = EvaluationModePolicy.serialFallbackReason(
                    runtime.sourceTags, runtime.rewrittenEntities);
            // 铁路回退增强：内容扫描未命中但源房间存在铁路（车厢实体或源房间轨道图节点）时，
            // 同样退回串行分支（铁轨网络是全局 SavedData，并行 lane 无法隔离）。
            if (fallbackReason == null && EvaluationRailwayTransfer.hasSourceRailway(
                    server, session, runtime.rewrittenEntities)) {
                fallbackReason = "create_railway";
            }
            if (fallbackReason != null && session.parallelAllowed()) {
                session.setSerialFallbackReason(fallbackReason);
                CreateCMPOR.LOGGER.info("评估会话 {} 检测到并行不安全内容（{}），本场退回串行分支",
                        session.id(), fallbackReason);
                notifyOwner(server, session, Component.literal("检测到 " + fallbackReason
                        + "，本场评估退回串行模式"));
            }
            data.changed();
            // staging 写入 future 已在逐区块操作中完成；同一 IOWorker 的 read 会看到 pending write，
            // 不在 ServerTick 上额外 flush/等待整个 staging worker。
            session.setState(EvaluationSession.State.STAGING_WRITTEN);
            data.changed();
            syncCriticalState(server, data);
            runtime.clearOperation();
            if (entities.hasEntities()) {
                CreateCMPOR.LOGGER.info("评估会话 {} 共检查 {} 个实体（车厢 {} 个）",
                        session.id(), entities.totalEntities(), entities.carriageUuids().size());
            }
            return;
        }
        if (runtime.operation == Operation.NONE) {
            runtime.chunk = pending.chunkPos();
            runtime.sourceFuture = EvaluationStorageBridge.readSourceRecords(room.level(), pending.chunkPos())
                    .thenCompose(records -> {
                        EvaluationStorageBridge.SourceChunk source;
                        try {
                            source = EvaluationStorageBridge.inspectSource(room.level(), records,
                                    runtime.backpackUuids, manifest.roomProjectionBounds());
                        } catch (IllegalStateException | EvaluationStorageBridge.UnsupportedContentException rejection) {
                            VirtualMachineErrors.rethrowIfPresent(rejection);
                            EvaluationCriticalJournal.rethrowIfPersistenceFailure(rejection);
                            if (CleanupFutures.containsCancellation(rejection) || CleanupFutures.isIoFailure(rejection)) {
                                throw rejection;
                            }
                            // Source validation can reject the room before this chunk starts writing.
                            return CompletableFuture.completedFuture(new StagedSource(null, rejection));
                        }
                        return runtime.staging.write(source.pos(), source.tag().copy())
                                .thenApply(ignored -> new StagedSource(source, null));
                    });
            runtime.operation = Operation.STAGING_WRITE;
            return;
        }
        if (!runtime.sourceFuture.isDone()) {
            return;
        }
        StagedSource staged = runtime.sourceFuture.join();
        if (staged.rejection() != null) throw staged.rejection();
        EvaluationStorageBridge.SourceChunk sourceChunk = staged.chunk();
        EvaluationManifest.ChunkRecord record = requireChunk(manifest, sourceChunk.pos());
        record.setHadSourceRecord(true);
        record.setDataVersion(sourceChunk.dataVersion());
        record.setSourceHash(sourceChunk.hash());
        // Expected staging content is the projection plus UUID isolation, not the raw source.
        record.setStagingHash(CanonicalNbtHasher.sha256(sourceChunk.tag()));
        record.setSourceStatus(EvaluationManifest.SourceStatus.HASHED);
        record.setStagingStatus(EvaluationManifest.StagingStatus.WRITTEN);
        runtime.sourceEntities.put(sourceChunk.pos(), sourceChunk.entities().copy());
        sourceChunk.poi().ifPresent(poi -> runtime.sourcePoi.put(sourceChunk.pos(), poi.copy()));
        runtime.sourceTags.put(sourceChunk.pos(), sourceChunk.tag().copy());
        data.changed();
        notifyCloneProgress(server, session, manifest);
        runtime.clearOperation();
    }

    private void tickStagingWritten(MinecraftServer server, EvaluationSavedData data,
                                    EvaluationSession session) {
        EvaluationManifest manifest = requireManifest(session);
        RuntimeState runtime = runtime(server, session);
        EvaluationManifest.ChunkRecord pending = manifest.chunks().stream()
                .filter(chunk -> chunk.stagingStatus() == EvaluationManifest.StagingStatus.WRITTEN)
                .findFirst().orElse(null);
        if (pending == null) {
            session.setState(EvaluationSession.State.STAGING_VERIFIED);
            data.changed();
            syncCriticalState(server, data);
            runtime.clearOperation();
            return;
        }
        if (runtime.operation == Operation.NONE) {
            runtime.chunk = pending.chunkPos();
            runtime.tagFuture = runtime.staging.read(pending.chunkPos());
            runtime.operation = Operation.STAGING_VERIFY;
            return;
        }
        if (!runtime.tagFuture.isDone()) {
            return;
        }
        Optional<CompoundTag> stored = runtime.tagFuture.join();
        CompoundTag tag = stored.orElseThrow(() ->
                new IllegalStateException("staging 区块缺失：" + runtime.chunk));
        validateStoredChunk(runtime.chunk, tag);
        manifest.requireRoomProjection(tag);
        String hash = CanonicalNbtHasher.sha256(tag);
        EvaluationManifest.ChunkRecord record = requireChunk(manifest, runtime.chunk);
        if (record.stagingHash() == null || record.stagingHash().isBlank()
                || !hash.equals(record.stagingHash())) {
            throw new IllegalStateException("staging 与预期房间投影摘要不一致：" + runtime.chunk);
        }
        record.setStagingHash(hash);
        record.setStagingStatus(EvaluationManifest.StagingStatus.VERIFIED);
        data.changed();
        notifyCloneProgress(server, session, manifest);
        runtime.clearOperation();
    }

    private void tickStagingVerified(MinecraftServer server, EvaluationSavedData data,
                                     EvaluationSession session) {
        EvaluationManifest manifest = requireManifest(session);
        manifest.roomProjectionBounds();
        ServerLevel target = requireTarget(server, manifest);
        RuntimeState runtime = runtime(server, session);
        if (shouldUseParallel(session)) {
            initializeParallelBranches(server, data, session);
            return;
        }
        if (session.branchCount() > ParallelEvaluationWorlds.LANE_COUNT
                && session.parallelAllowed()) {
            session.setSerialFallbackReason("parallel_lanes_exceeded");
            CreateCMPOR.LOGGER.info("评估会话 {} 分支数 {} 超过并行 lane {}，退回串行分支",
                    session.id(), session.branchCount(), ParallelEvaluationWorlds.LANE_COUNT);
            data.changed();
        }
        if (publishingSession == null) {
            publishingSession = session.id();
        } else if (!publishingSession.equals(session.id())) {
            return;
        }
        List<ChunkPos> targets = chunkPositions(manifest);
        if (runtime.footprintIndex >= targets.size()) {
            manifest.setTargetWriteIntent(true);
            boolean hasRailway = runtime.rewrittenEntities.values().stream()
                    .flatMap(List::stream)
                    .anyMatch(tag -> EvaluationEntityInspector.CARRIAGE_CONTRAPTION_ID
                            .equals(tag.getString("id")));
            session.setState(hasRailway
                    ? EvaluationSession.State.RAILWAY_TRANSFER
                    : EvaluationSession.State.PUBLISHING);
            data.changed();
            syncCriticalState(server, data);
            runtime.clearOperation();
            CreateCMPOR.LOGGER.info("评估会话 {} 冲突检查完成，进入{}", session.id(), hasRailway ? "铁路事务" : "发布");
            return;
        }
        ChunkPos pos = targets.get(runtime.footprintIndex);
        if (!EvaluationStorageBridge.isChunkIdle(target, pos)) {
            throw new TargetConflictException("目标 chunk 已加载或仍在卸载：" + pos);
        }
        if (runtime.operation == Operation.NONE) {
            runtime.chunk = pos;
            runtime.storedFuture = EvaluationStorageBridge.readStoredRecords(target, pos);
            runtime.operation = Operation.TARGET_CONFLICT_CHECK;
            return;
        }
        if (!runtime.storedFuture.isDone()) {
            return;
        }
        EvaluationStorageBridge.StoredRecords records = runtime.storedFuture.join();
        EvaluationManifest.ChunkRecord roomChunk = manifest.chunk(pos);
        if (roomChunk != null) {
            roomChunk.setHadTargetRecord(!records.allAbsent());
        }
        if (!records.allAbsent()) {
            throw new TargetConflictException("目标存储已存在未知记录：" + pos);
        }
        runtime.footprintIndex++;
        runtime.clearOperation();
    }

    private static boolean shouldUseParallel(EvaluationSession session) {
        return session.branchCount() > 1
                && session.parallelAllowed()
                && session.parallelBranches().isEmpty()
                && session.branchCount() <= ParallelEvaluationWorlds.LANE_COUNT;
    }

    private void initializeParallelBranches(MinecraftServer server, EvaluationSavedData data,
                                            EvaluationSession session) {
        EvaluationManifest base = requireManifest(session);
        List<EvaluationBranch> branches = new ArrayList<>();
        for (int index = 0; index < session.branchCount(); index++) {
            EvaluationManifest branchManifest = base.copyForBranchTarget(
                    ParallelEvaluationWorlds.lane(index));
            branches.add(new EvaluationBranch(index, UUID.randomUUID(), branchManifest));
        }
        session.setParallelBranches(branches);
        session.setState(EvaluationSession.State.PARALLEL_PREPARING);
        data.changed();
        syncCriticalState(server, data);
        CreateCMPOR.LOGGER.info("评估会话 {} 建立并行分支：{} 个独立 lane",
                session.id(), branches.size());
        notifyOwner(server, session, Component.literal("检测到并行输入，使用并行评估（"
                + branches.size() + " 个独立空间）"));
    }

    private void tickParallelPreparing(MinecraftServer server, EvaluationSavedData data,
                                       EvaluationSession session) {
        if (session.parallelBranches().isEmpty()) {
            requestCleanup(server, data, session, "message.createcmpor.evaluation.clone_failed");
            return;
        }
        RuntimeState source = runtime(server, session);
        for (EvaluationBranch branch : session.parallelBranches()) {
            RuntimeState branchRuntime = runtimeSharing(branch.branchId(), source);
            if (branchRuntime.rewrittenEntities.isEmpty()) {
                branchRuntime.rewrittenEntities = new LinkedHashMap<>(source.rewrittenEntities);
            }
            if (branchRuntime.sourcePoi.isEmpty()) {
                branchRuntime.sourcePoi.putAll(source.sourcePoi);
            }
        }
        session.setState(EvaluationSession.State.PARALLEL_PUBLISHING);
        data.changed();
        syncCriticalState(server, data);
    }

    private void tickParallelPublishing(MinecraftServer server, EvaluationSavedData data,
                                        EvaluationSession session) {
        if (session.parallelBranches().isEmpty()) {
            requestCleanup(server, data, session, "message.createcmpor.evaluation.clone_failed");
            return;
        }
        boolean allPublished = true;
        for (EvaluationBranch branch : session.parallelBranches()) {
            if (branch.phase() == EvaluationBranch.Phase.STAGED) {
                branch.setPhase(EvaluationBranch.Phase.PUBLISHING);
            }
            if (branch.phase() == EvaluationBranch.Phase.PUBLISHING) {
                tickParallelPublishBranch(server, data, session, branch);
                allPublished = false;
            } else if (branch.phase() != EvaluationBranch.Phase.PUBLISHED
                    && branch.phase() != EvaluationBranch.Phase.EVALUATING) {
                allPublished = false;
            }
        }
        if (!allPublished) {
            return;
        }
        session.setState(EvaluationSession.State.PARALLEL_PUBLISHED);
        data.changed();
        syncCriticalState(server, data);
        notifyOwner(server, session, Component.literal("并行副本全部发布完成"));
    }

    private void tickParallelPublishBranch(MinecraftServer server, EvaluationSavedData data,
                                           EvaluationSession session, EvaluationBranch branch) {
        EvaluationManifest manifest = branch.manifest();
        manifest.roomProjectionBounds();
        ServerLevel target = requireTarget(server, manifest);
        RuntimeState runtime = runtime(server, branch.branchId(), manifest);
        if (!manifest.targetWriteIntent()) {
            List<ChunkPos> targets = chunkPositions(manifest);
            if (runtime.footprintIndex >= targets.size()) {
                manifest.setTargetWriteIntent(true);
                data.changed();
                syncCriticalState(server, data);
                runtime.clearOperation();
                return;
            }
            ChunkPos pos = targets.get(runtime.footprintIndex);
            if (!EvaluationStorageBridge.isChunkIdle(target, pos)) {
                throw new TargetConflictException("并行目标 chunk 已加载或仍在卸载：" + pos);
            }
            if (runtime.operation == Operation.NONE) {
                runtime.chunk = pos;
                runtime.storedFuture = EvaluationStorageBridge.readStoredRecords(target, pos);
                runtime.operation = Operation.TARGET_CONFLICT_CHECK;
                return;
            }
            if (!runtime.storedFuture.isDone()) {
                return;
            }
            EvaluationStorageBridge.StoredRecords records = runtime.storedFuture.join();
            if (!records.allAbsent()) {
                throw new TargetConflictException("并行目标存储已存在未知记录：" + pos);
            }
            runtime.footprintIndex++;
            runtime.clearOperation();
            return;
        }

        EvaluationManifest.ChunkRecord unwritten = manifest.chunks().stream()
                .filter(chunk -> chunk.publishStatus() == EvaluationManifest.PublishStatus.NONE)
                .findFirst().orElse(null);
        if (unwritten != null) {
            tickTargetWrite(server, data, session, target, manifest, runtime, unwritten);
            return;
        }
        EvaluationManifest.ChunkRecord unverified = manifest.chunks().stream()
                .filter(chunk -> chunk.publishStatus() == EvaluationManifest.PublishStatus.WRITTEN)
                .findFirst().orElse(null);
        if (unverified != null) {
            tickTargetVerify(server, data, session, target, manifest, runtime, unverified);
            return;
        }

        EvaluationTicketManager.add(target, manifest);
        manifest.setTicketsAdded(true);
        syncCriticalState(server, data);
        loadChunksToFull(session, target, manifest, runtime);
        EvaluationTicketManager.setChunksForced(target, manifest, true);
        runtime.clearOperation();
        branch.setPhase(EvaluationBranch.Phase.PUBLISHED);
        CreateCMPOR.LOGGER.info("评估会话 {} 并行分支 {}/{} 已发布到 {}",
                session.id(), branch.index() + 1, session.branchCount(), manifest.targetDimension().location());
    }

    private void tickParallelPublished(MinecraftServer server, EvaluationSavedData data,
                                       EvaluationSession session) {
        boolean allReady = true;
        for (EvaluationBranch branch : session.parallelBranches()) {
            EvaluationManifest manifest = branch.manifest();
            ServerLevel target = requireTarget(server, manifest);
            if (branch.targetReady()) {
                continue;
            }
            if (EvaluationTicketManager.allReady(target, manifest)) {
                manifest.setTargetReady(true);
                branch.setTargetReady(true);
                branch.setPhase(EvaluationBranch.Phase.EVALUATING);
                data.changed();
                syncCriticalState(server, data);
                CreateCMPOR.LOGGER.info("评估会话 {} 并行分支 {}/{} 达到 BLOCK_TICKING",
                        session.id(), branch.index() + 1, session.branchCount());
            } else {
                allReady = false;
            }
        }
        if (!allReady) {
            return;
        }
        session.setState(EvaluationSession.State.PARALLEL_EVALUATING);
        data.changed();
        syncCriticalState(server, data);
        EvaluationScheduler.startParallel(server, session);
        notifyOwner(server, session, Component.literal("并行副本全部就绪，开始评估"));
    }

    private void tickRailwayTransfer(MinecraftServer server, EvaluationSavedData data,
                                     EvaluationSession session) {
        EvaluationManifest manifest = requireManifest(session);
        RuntimeState runtime = runtime(server, session);
        List<CompoundTag> allEntities = new ArrayList<>();
        runtime.rewrittenEntities.values().forEach(allEntities::addAll);
        EvaluationRailwayTransfer.prepare(server, session, manifest, allEntities);
        session.setState(EvaluationSession.State.PUBLISHING);
        data.changed();
        syncCriticalState(server, data);
        CreateCMPOR.LOGGER.info("评估会话 {} 铁路事务完成，共 {} 列火车，开始发布 {} 个区块",
                session.id(), manifest.railwayRecords().size(), manifest.chunks().size());
    }

    /**
     * 采集房间产线的微缩预览快照（0.4.0）。
     *
     * <p>数据源必须是<b>评估副本</b>：固化阶段源房间早已卸载（评估开始前就要求源房间卸载），
     * 而副本此刻仍被强制加载，且内容 = 评估终态。多分支时各副本内容相同，取第一个可用副本即可。
     *
     * <p>任何失败都返回 {@code null}——预览是纯装饰，绝不允许影响固化。
     */
    @Nullable
    private static PreviewSnapshot capturePreview(MinecraftServer server, EvaluationSession session) {
        if (!Config.ENABLE_FACTORY_PREVIEW.get()) {
            return null;
        }
        if (session.roomCode() == null || session.roomCode().isBlank()) {
            return null;
        }
        Optional<RoomInstance> room = CompactMachines.room(server, session.roomCode());
        if (room.isEmpty()) {
            CreateCMPOR.LOGGER.warn("[预览] 会话 {} 找不到房间 {}，跳过预览采集", session.id(), session.roomCode());
            return null;
        }
        ServerLevel copyLevel = null;
        for (EvaluationManifest manifest : session.parallelBranchManifests()) {
            ServerLevel candidate = server.getLevel(manifest.targetDimension());
            if (candidate != null) {
                copyLevel = candidate;
                break;
            }
        }
        if (copyLevel == null) {
            var singleDimension = session.liveCopyDimension();
            copyLevel = singleDimension == null ? null : server.getLevel(singleDimension);
        }
        if (copyLevel == null) {
            CreateCMPOR.LOGGER.warn("[预览] 会话 {} 的评估副本维度未加载，跳过预览采集", session.id());
            return null;
        }
        return captureRoomPreview(copyLevel, room.get());
    }

    @Nullable
    private static PreviewSnapshot captureRoomPreview(ServerLevel level, RoomInstance room) {
        try {
            return PreviewCapture.capture(level, room.boundaries().innerBounds(), Config.PREVIEW_MAX_VOLUME.get());
        } catch (Throwable error) {
            VirtualMachineErrors.rethrowIfPresent(error);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(error);
            CreateCMPOR.LOGGER.warn("[预览] 采集异常，跳过预览", error);
            return null;
        }
    }

    private void tickSolidifying(MinecraftServer server, EvaluationSavedData data,
                                 EvaluationSession session) {
        EvaluationObservationManager.exitPlayersFromSessionCopies(
                server, session, "message.createcmpor.observation.finished");
        EvaluationVerdict.Result lastResult = session.evaluationResult();
        if (lastResult == null || lastResult.rejected()) {
            requestCleanup(server, data, session, "message.createcmpor.evaluation.clone_failed");
            return;
        }
        // 结果列表：单分支用最后一次判定；多分支用全部 branchResults（advanceBranch 已逐个记录）
        List<EvaluationVerdict.Result> results = new ArrayList<>(session.branchResults());
        if (results.isEmpty()) {
            results.add(lastResult);
        }
        // §5.3 固化前可触发性校验：触发物品不在该模式的输入表中 ⇒ 玩家永远喂不进去 ⇒ 该模式无法激活。
        // 任一分支不满足即**整场放弃固化**（此时世界尚未改动，交给清理 + 回滚恢复原机器）。
        // 返回的每个 Component 自带"哪个分支的哪个物品"的**本地化**描述，直接拼接，不得降级成 String。
        List<Component> untriggerable = EvaluationVerdict.untriggerableModes(results);
        if (!untriggerable.isEmpty()) {
            Component detail = untriggerable.stream()
                    .reduce((a, b) -> a.copy().append(Component.literal("  ")).append(b))
                    .orElse(Component.empty());
            notifyOwner(server, session, Component.translatable(
                    "message.createcmpor.evaluation.untriggerable_mode")
                    .append(Component.literal(" ")).append(detail));
            CreateCMPOR.LOGGER.warn("评估会话 {} 固化取消：{} 个模式不可触发（{}）", session.id(),
                    untriggerable.size(),
                    String.join("; ", untriggerable.stream().map(Component::getString).toList()));
            requestCleanup(server, data, session, "message.createcmpor.evaluation.untriggerable_mode");
            return;
        }
        ServerLevel machineLevel = server.getLevel(session.machinePos().dimension());
        if (machineLevel == null) {
            throw new IllegalStateException("机器维度未加载：" + session.machinePos().dimension().location());
        }
        // 评估路径仍从副本采集终态预览。
        installFactory(machineLevel, session, results, capturePreview(server, session));
        session.setFactoryInstalled(true);
        session.setState(EvaluationSession.State.CLEANING);
        data.changed();
        syncCriticalState(server, data);
        notifyOwner(server, session, Component.translatable("message.createcmpor.factory.installed"));
        CreateCMPOR.LOGGER.info("评估会话 {} 已在 {} 固化 1 个工厂（{} 个互斥模式），开始清理副本",
                session.id(), session.machinePos().pos(), results.size());
    }

    static void installPortlessFactory(ServerLevel machineLevel, EvaluationSession session, RoomInstance room) {
        PreviewSnapshot preview = Config.ENABLE_FACTORY_PREVIEW.get() ? captureRoomPreview(room.level(), room) : null;
        installFactory(machineLevel, session, List.of(EvaluationVerdict.noPorts()), preview);
    }

    /** 每个房间只固化一台工厂。评估结果、还原镜像和索引由两条路径共用。 */
    private static void installFactory(ServerLevel machineLevel, EvaluationSession session,
                                       List<EvaluationVerdict.Result> results, @Nullable PreviewSnapshot preview) {
        BlockPos basePos = session.machinePos().pos();
        machineLevel.removeBlockEntity(basePos);
        machineLevel.setBlockAndUpdate(basePos,
                ModBlocks.FACTORY.get().defaultBlockState().setValue(FactoryBlock.ENCASED, false));
        if (!(machineLevel.getBlockEntity(basePos) instanceof FactoryBlockEntity factory)) {
            throw new IllegalStateException("工厂方块实体未创建 @" + basePos);
        }
        factory.setRoomCode(session.roomCode());
        factory.installModes(results);
        // I5：应力档案固定，不随模式切换；还原镜像和预览也各只写一份。
        factory.installRestoreData(session.originalState(), session.originalBlockEntityNbt(),
                mergeStressProfiles(results));
        factory.installPreview(preview);
        FactoryIndexSavedData.get(machineLevel.getServer()).registerFactory(session.roomCode(),
                List.of(session.machinePos()));
    }

    /**
     * I5：把 N 个分支的应力档案**保守合并**成一份固定档案（安装时定死，不随模式切换）。
     *
     * <p><b>硬约束：强制单一角色——只要存在任何消耗，就绝不提供。</b>不能只做逐字段
     * max/min：单个分支的档案**自身可以是双轴**的（{@code StressEvaluationRegistry} 按 networkId
     * 分别累加，房间里同时存在电源网络与负载网络时 {@code inputSU > 0} 且 {@code outputSU > 0}），
     * 此时 {@code outSU} 谁也拉不到 0 ⇒ {@code isProvide() && isConsume()} 同时为真 ⇒ 工厂成为
     * "自转的源"，消耗型模式评估时测得的外部应力根本没付 = 白拿应力。</p>
     *
     * <ul>
     *   <li>存在任一消耗分支（含混合、含单分支自身双轴）→ **纯消耗**：{@code (max inSU, max inRPM, 0, 0)}；</li>
     *   <li>全为供给型 → **纯供给**：{@code (0, 0, min outSU, min outRPM)}（宁可少供，不可多供）；</li>
     *   <li>全为 EMPTY → {@link StressProfile#EMPTY}。</li>
     * </ul>
     *
     * <p>已知代价（刻意保守，方向是"少产"而非"超发"）：全消耗房间里的"纯供给"分支会失去供电能力
     * ⇒ 激活它时下游拿不到应力；{@code outRPM = min(…)} 会把下游转速统一压到最慢分支。</p>
     */
    private static StressProfile mergeStressProfiles(List<EvaluationVerdict.Result> results) {
        float maxInputSU = 0f;
        float maxInputRPM = 0f;
        float minOutputSU = Float.MAX_VALUE;
        float minOutputRPM = Float.MAX_VALUE;
        boolean anyConsume = false;
        boolean anyProvide = false;
        for (EvaluationVerdict.Result result : results) {
            StressProfile profile = result.stressProfile() == null
                    ? StressProfile.EMPTY : result.stressProfile();
            maxInputSU = Math.max(maxInputSU, profile.inputSU());
            maxInputRPM = Math.max(maxInputRPM, profile.inputRPM());
            minOutputSU = Math.min(minOutputSU, profile.outputSU());
            minOutputRPM = Math.min(minOutputRPM, profile.outputRPM());
            anyConsume |= profile.inputSU() > 0f;
            anyProvide |= profile.outputSU() > 0f;
        }
        if (anyConsume) {
            return new StressProfile(maxInputSU, maxInputRPM, 0f, 0f);
        }
        if (anyProvide) {
            return new StressProfile(0f, 0f, minOutputSU, minOutputRPM);
        }
        return StressProfile.EMPTY;
    }

    private void tickPublishing(MinecraftServer server, EvaluationSavedData data,
                                EvaluationSession session) {
        EvaluationManifest manifest = requireManifest(session);
        manifest.roomProjectionBounds();
        ServerLevel target = requireTarget(server, manifest);
        RuntimeState runtime = runtime(server, session);

        EvaluationManifest.ChunkRecord unwritten = manifest.chunks().stream()
                .filter(chunk -> chunk.publishStatus() == EvaluationManifest.PublishStatus.NONE)
                .findFirst().orElse(null);
        if (unwritten != null) {
            tickTargetWrite(server, data, session, target, manifest, runtime, unwritten);
            return;
        }
        EvaluationManifest.ChunkRecord unverified = manifest.chunks().stream()
                .filter(chunk -> chunk.publishStatus() == EvaluationManifest.PublishStatus.WRITTEN)
                .findFirst().orElse(null);
        if (unverified != null) {
            tickTargetVerify(server, data, session, target, manifest, runtime, unverified);
            return;
        }

        session.setState(EvaluationSession.State.PUBLISHED);
        data.changed();
        syncCriticalState(server, data);
        EvaluationTicketManager.add(target, manifest);
        manifest.setTicketsAdded(true);
        syncCriticalState(server, data);
        // 主动在主线程把房间 chunk 加载到 FULL：依赖后台 worldgen 调度在空闲维度上很慢，
        // getChunk(requireChunk=true) 会就地驱动 worldgen 直到 chunk 可加载。
        loadChunksToFull(session, target, manifest, runtime);
        // 无玩家维度实体不 tick（ServerLevel emptyTime 门控），forced chunk 模拟玩家加载。
        EvaluationTicketManager.setChunksForced(target, manifest, true);
        // 铁路：加载后自动建图 + train 复制注册（车厢实体首次 tick 前完成）
        if (!manifest.railwayRecords().isEmpty()) {
            EvaluationRailwayTransfer.setup(target, session, manifest);
            data.changed();
            syncCriticalState(server, data);
            CreateCMPOR.LOGGER.info("评估会话 {} 铁路复制完成：{} 列火车已注册到 eval_world",
                    session.id(), manifest.railwayRecords().size());
        }
        runtime.clearOperation();
        publishingSession = null;
        notifyOwner(server, session, Component.translatable("message.createcmpor.evaluation.published"));
    }

    private static void loadChunksToFull(EvaluationSession session, ServerLevel target,
                                         EvaluationManifest manifest, RuntimeState runtime) {
        AABB bounds = manifest.roomBounds();
        boolean clearHeat = session.purified();
        if (clearHeat && Config.PURIFICATION_FALLBACK_ON_CONTRAPTION.get()
                && runtime.rewrittenEntities.values().stream().flatMap(List::stream)
                        .anyMatch(EvaluationEntityInspector::containsContraption)) {
            session.markDynamicStructureFound();
            clearHeat = false;
        }
        List<LevelChunk> loaded = new ArrayList<>();
        for (EvaluationManifest.ChunkRecord record : manifest.chunks()) {
            var access = target.getChunkSource().getChunk(
                    record.chunkPos().x, record.chunkPos().z, ChunkStatus.FULL, true);
            if (!(access instanceof LevelChunk chunk)) {
                throw new IllegalStateException("目标 chunk 无法加载到 FULL：" + record.chunkPos());
            }
            if (clearHeat) {
                loaded.add(chunk);
            }
        }
        // 复制内容已校验，副本的方块实体还未开始 tick。
        for (LevelChunk chunk : loaded) {
            EvaluationBurnerHeat.clear(target, chunk, bounds);
        }
        CreateCMPOR.LOGGER.info("评估会话 {} 的 {} 个房间 chunk 已加载到 FULL，等待 BLOCK_TICKING",
                session.id(), manifest.chunks().size());
    }

    private void tickTargetWrite(MinecraftServer server, EvaluationSavedData data,
                                 EvaluationSession session, ServerLevel target,
                                 EvaluationManifest manifest, RuntimeState runtime,
                                 EvaluationManifest.ChunkRecord record) {
        if (runtime.operation == Operation.NONE) {
            runtime.chunk = record.chunkPos();
            runtime.tagFuture = runtime.staging.read(record.chunkPos());
            runtime.operation = Operation.TARGET_READ_STAGING;
            return;
        }
        if (runtime.operation == Operation.TARGET_READ_STAGING) {
            if (!runtime.tagFuture.isDone()) {
                return;
            }
            CompoundTag tag = runtime.tagFuture.join().orElseThrow(() ->
                    new IllegalStateException("发布时 staging 区块缺失：" + runtime.chunk));
            validateStoredChunk(runtime.chunk, tag);
            manifest.requireRoomProjection(tag);
            // 发布阶段不再做哈希比较：staging 是本会话私有目录，校验阶段（tickStagingWritten）
            // 已确认其内容完整；第三方模组可能在区块写盘/读盘路径给 NBT 附加字段，
            // 反复比较 sourceHash 会因附加字段误判。直接以 staging 内容写入目标。
            runtime.writeFuture = EvaluationStorageBridge.chunkStorage(target).write(runtime.chunk, tag.copy());
            runtime.operation = Operation.TARGET_WRITE;
            return;
        }
        if (!runtime.writeFuture.isDone()) {
            return;
        }
        // ChunkStorage.write 已完成，不再同步等待实体/POI worker；把辅助写入提交后分帧检查。
        runtime.writeFuture.join();
        if (runtime.auxiliaryWriteFuture == null) {
            List<CompletableFuture<Void>> auxiliaryWrites = new ArrayList<>();
            // 同窗口写入改写后的实体记录（目标 chunk 实体尚未加载，emptyChunks 无缓存）
            List<CompoundTag> entities = runtime.rewrittenEntities.get(runtime.chunk);
            if (entities != null && !entities.isEmpty()) {
                ListTag entityList = new ListTag();
                entities.forEach(entityList::add);
                auxiliaryWrites.add(EvaluationStorageBridge.writeEntities(target, runtime.chunk, entityList));
            }
            // 同窗口写入源 POI 记录（目标 chunk 未加载，POI 存储无缓存）
            CompoundTag poi = runtime.sourcePoi.get(runtime.chunk);
            if (poi != null) {
                auxiliaryWrites.add(EvaluationStorageBridge.writePoi(target, runtime.chunk, poi));
            }
            runtime.auxiliaryWriteFuture = VirtualMachineErrors.allOf(
                    auxiliaryWrites.toArray(CompletableFuture[]::new));
            return;
        }
        if (!runtime.auxiliaryWriteFuture.isDone()) {
            return;
        }
        runtime.auxiliaryWriteFuture.join();
        record.setPublishStatus(EvaluationManifest.PublishStatus.WRITTEN);
        data.changed();
        notifyCloneProgress(server, session, manifest);
        runtime.clearOperation();
    }

    private void tickTargetVerify(MinecraftServer server, EvaluationSavedData data,
                                  EvaluationSession session, ServerLevel target,
                                  EvaluationManifest manifest, RuntimeState runtime,
                                  EvaluationManifest.ChunkRecord record) {
        if (runtime.operation == Operation.NONE) {
            runtime.chunk = record.chunkPos();
            runtime.storedFuture = EvaluationStorageBridge.readStoredRecords(target, record.chunkPos());
            runtime.operation = Operation.TARGET_VERIFY;
            return;
        }
        if (!runtime.storedFuture.isDone()) {
            return;
        }
        EvaluationStorageBridge.StoredRecords records = runtime.storedFuture.join();
        CompoundTag tag = records.chunk().orElseThrow(() ->
                new IllegalStateException("目标区块回读缺失：" + runtime.chunk));
        // POI：本会话写入过则校验内容一致；未写入则必须为空（POI 复制参与评估后允许写入）。
        CompoundTag expectedPoi = runtime.sourcePoi.get(runtime.chunk);
        if (records.poi().isPresent()) {
            if (expectedPoi == null) {
                throw new IllegalStateException("目标区块意外生成 POI 记录：" + runtime.chunk);
            }
            if (!records.poi().get().getCompound("Sections")
                    .equals(expectedPoi.getCompound("Sections"))) {
                throw new IllegalStateException("目标区块 POI 记录与写入不一致：" + runtime.chunk);
            }
        } else if (expectedPoi != null) {
            throw new IllegalStateException("目标区块 POI 记录回读缺失：" + runtime.chunk);
        }
        // 实体：本会话写入过则校验内容一致；未写入则必须为空（Phase 5 起实体允许复制）。
        List<CompoundTag> expectedEntities = runtime.rewrittenEntities.get(runtime.chunk);
        if (records.entities().isPresent()) {
            if (expectedEntities == null || expectedEntities.isEmpty()) {
                throw new IllegalStateException("目标区块意外生成实体记录：" + runtime.chunk);
            }
            ListTag expectedList = new ListTag();
            expectedEntities.forEach(expectedList::add);
            if (!records.entities().get().getList("Entities", net.minecraft.nbt.Tag.TAG_COMPOUND)
                    .equals(expectedList)) {
                throw new IllegalStateException("目标区块实体记录与写入不一致：" + runtime.chunk);
            }
        } else if (expectedEntities != null && !expectedEntities.isEmpty()) {
            throw new IllegalStateException("目标区块实体记录回读缺失：" + runtime.chunk);
        }
        validateStoredChunk(runtime.chunk, tag);
        manifest.requireRoomProjection(tag);
        String hash = CanonicalNbtHasher.sha256(tag);
        // 目标读回比较：用校验阶段记录的 stagingHash（同一内容、忽略第三方附加字段），
        // 不再与 sourceHash 比（源快照不含写盘路径附加的字段，必然不同）。
        if (record.stagingHash() == null || record.stagingHash().isBlank()
                || !hash.equals(record.stagingHash())) {
            throw new IllegalStateException("目标区块摘要不一致：" + runtime.chunk);
        }
        record.setTargetHash(hash);
        record.setPublishStatus(EvaluationManifest.PublishStatus.VERIFIED);
        data.changed();
        notifyCloneProgress(server, session, manifest);
        runtime.clearOperation();
    }

    private void tickPublished(MinecraftServer server, EvaluationSavedData data,
                               EvaluationSession session) {
        EvaluationManifest manifest = requireManifest(session);
        // Legacy manifests must never reach chunk tickets or evaluation.
        manifest.roomProjectionBounds();
        if (manifest.targetReady()) {
            return;
        }
        ServerLevel target = requireTarget(server, manifest);
        if (EvaluationTicketManager.allReady(target, manifest)) {
            manifest.setTargetReady(true);
            data.changed();
            syncCriticalState(server, data);
            notifyOwner(server, session, Component.translatable("message.createcmpor.evaluation.copy_ready"));
            CreateCMPOR.LOGGER.info("评估会话 {} 的 eval_world 副本已达到 BLOCK_TICKING", session.id());
            // Phase 6 接管：进入评估
            session.setState(EvaluationSession.State.EVALUATING);
            data.changed();
            syncCriticalState(server, data);
            EvaluationScheduler.start(target, session, manifest);
            return;
        }
        session.tickState();
        data.changed();
        if (session.stateTicks() % 100 == 1) {
            EvaluationTicketManager.logPending(target, manifest);
        }
    }

    static boolean isUnpublishedPreparation(EvaluationSession session) {
        EvaluationManifest manifest = session.manifest();
        return manifest != null && session.id().equals(manifest.sessionId())
                && !session.hasParallelBranches() && session.branchIndex() == 0 && !session.branchTransitionPending()
                && !session.factoryInstalled() && !session.cleanTargetOnCancel() && !manifest.targetWriteIntent()
                && !manifest.ticketsAdded() && !manifest.targetReady()
                && manifest.railwayRecords().isEmpty() && manifest.backpackUuids().isEmpty()
                && manifest.chunks().stream().allMatch(chunk ->
                        chunk.publishStatus() == EvaluationManifest.PublishStatus.NONE && !chunk.hadTargetRecord());
    }

    void finishUnpublishedPreparationOnBreak(MinecraftServer server, EvaluationSavedData data,
                                             EvaluationSession session) {
        if (session.state() != EvaluationSession.State.CLEANING || !isUnpublishedPreparation(session)) return;
        EvaluationManifest manifest = requireManifest(session);
        RuntimeState runtime = runtimes.get(session.id());
        long now = cleanupTick(server);
        if (!prepareCleanupAttempt(server, data, manifest, runtime, now)) return;
        try {
            cleanupProgress(session, session.id(), now).phase(CleanupProgress.Phase.FINALIZE, now);
            if (runtime != null) runtime.cleanupStage = CleanupRecovery.STAGE_FINALIZE;
            if (!prepareRuntimeClose(session.id())) return;
            EvaluationStorageBridge.deleteStaging(server, manifest);
            finishRollbackCleanup(server, data, session, manifest, now);
        } catch (RuntimeException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            recordCleanupFailure(server, data, manifest, runtime, now, CleanupRecovery.STAGE_FINALIZE, exception, null);
        }
    }

    private void tickCleaning(MinecraftServer server, EvaluationSavedData data,
                              EvaluationSession session) {
        if (session.hasParallelBranches()) {
            tickParallelCleaning(server, data, session);
            return;
        }
        EvaluationManifest manifest = requireManifest(session);
        RuntimeState existing = runtimes.get(session.id());
        long now = cleanupTick(server);
        CleanupProgress progress = cleanupProgress(session, session.id(), now);
        if (!prepareCleanupAttempt(server, data, manifest, existing, now)) return;
        try {
            ServerLevel target = server.getLevel(manifest.targetDimension());
            if (target == null) {
                recordCleanupFailure(server, data, manifest, existing, now, CleanupRecovery.STAGE_PREPARE,
                        null, CleanupRecovery.REASON_MISSING_DIMENSION);
                return;
            }
            RuntimeState runtime = runtime(server, session);
            runtime.cleanupStage = CleanupRecovery.STAGE_REMOVE_TICKETS;
            if (!runtime.ticketsRemoved) {
                progress.phase(CleanupProgress.Phase.REMOVE_TICKETS, now);
                if (runtime.ticketRemoveCursor == null) {
                    runtime.ticketRemoveCursor = new EvaluationTicketManager.RemoveCursor();
                }
                boolean removed = runtime.ticketRemoveCursor.advance(target, manifest, true);
                progress.advance(CleanupProgress.Phase.REMOVE_TICKETS,
                        runtime.ticketRemoveCursor.processedOperations(manifest.chunks().size()), now);
                if (!removed) return;
                manifest.setTicketsAdded(false);
                manifest.setTargetReady(false);
                runtime.ticketsRemoved = true;
                syncCriticalState(server, data);
                return;
            }
            runtime.cleanupStage = CleanupRecovery.STAGE_RELEASE_REFERENCES;
            if (!runtime.evaluationCleaned) {
                progress.phase(CleanupProgress.Phase.RELEASE_REFERENCES, now);
                EvaluationScheduler.cleanup(session.id(), session.roomCode());
                runtime.evaluationCleaned = true;
                progress.advance(CleanupProgress.Phase.RELEASE_REFERENCES, 1, now);
            }
            if (!runtime.railwayCleaned) {
                progress.phase(CleanupProgress.Phase.RELEASE_REFERENCES, now);
                EvaluationRailwayTransfer.cleanup(target, session, manifest);
                runtime.railwayCleaned = true;
                progress.advance(CleanupProgress.Phase.RELEASE_REFERENCES, 2, now);
                syncCriticalState(server, data);
            }
            if (!runtime.backpackCleaned) {
                if (!com.yansunsky.createcmpor.compat.inventory.SophisticatedBackpackIsolation
                        .deleteContents(manifest.backpackUuids().values())) {
                    CreateCMPOR.LOGGER.warn("评估会话 {} 精妙背包副本内容清理失败，残留 {} 个不可达 UUID",
                            session.id(), manifest.backpackUuids().size());
                }
                runtime.backpackCleaned = true;
            }
            if (manifest.targetWriteIntent() || session.cleanTargetOnCancel()) {
                if (!advanceCleanupRecords(target, manifest, runtime, progress, now)) return;
                manifest.setTargetWriteIntent(false);
                session.clearCleanTargetOnCancel();
                for (EvaluationManifest.ChunkRecord chunk : manifest.chunks()) {
                    chunk.setPublishStatus(EvaluationManifest.PublishStatus.CLEANED);
                }
                // Old target completion is durable before resetting the next branch's budget.
                syncCriticalState(server, data);
            }

            runtime.cleanupStage = CleanupRecovery.STAGE_FINALIZE;
            progress.phase(CleanupProgress.Phase.FINALIZE, now);
            EvaluationObservationManager.exitPlayersFromSessionCopies(
                    server, session, "message.createcmpor.observation.finished");
            if (!prepareRuntimeClose(session.id())) return;
            EvaluationStorageBridge.deleteStaging(server, manifest);
            if (session.factoryInstalled()) {
                EvaluationManager.removeAfterCriticalCommit(server, data, session);
                closeRuntime(session.id());
                finishCleanupTarget(session, session.id(), manifest, now);
                removeCleanupProgress(session.id());
                var owner = server.getPlayerList().getPlayer(session.owner());
                if (owner != null) {
                    owner.displayClientMessage(Component.translatable("message.createcmpor.factory.ready"), false);
                    owner.displayClientMessage(Component.translatable("message.createcmpor.factory.revert_hint"), false);
                }
                CreateCMPOR.LOGGER.info("评估会话 {} 固化收尾完成：副本已清理，工厂就绪", session.id());
                return;
            }
            if (session.branchTransitionPending() && session.branchIndex() < session.branchCount()) {
                // Commit the completed old target while its owner and room lock are still retained.
                syncCriticalState(server, data);
                closeRuntime(session.id());
                session.clearBranchTransitionPending();
                manifest.resetForBranch();
                session.setState(EvaluationSession.State.STAGING_SOURCE);
                data.changed();
                syncCriticalState(server, data);
                finishCleanupTarget(session, session.id(), manifest, now);
                removeCleanupProgress(session.id());
                CreateCMPOR.LOGGER.info("评估会话 {} 分支 {}/{} 副本已清理，开始下一分支克隆",
                        session.id(), session.branchIndex(), session.branchCount());
                return;
            }
            finishRollbackCleanup(server, data, session, manifest, now);
        } catch (RuntimeException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            RuntimeState runtime = runtimes.get(session.id());
            recordCleanupFailure(server, data, manifest, runtime, now,
                    runtime == null ? CleanupRecovery.STAGE_PREPARE : runtime.cleanupStage, exception, null);
        }
    }

    private void finishRollbackCleanup(MinecraftServer server, EvaluationSavedData data, EvaluationSession session,
                                       EvaluationManifest manifest, long now) {
        session.setState(EvaluationSession.State.ROLLING_BACK);
        data.changed();
        try {
            syncCriticalState(server, data);
        } catch (RuntimeException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            session.setState(EvaluationSession.State.CLEANING);
            data.changed();
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            throw exception;
        }
        closeRuntime(session.id());
        finishCleanupTarget(session, session.id(), manifest, now);
        removeCleanupProgress(session.id());
    }

    /** One strict idle/delete/verify attempt. Neither successful substeps nor WAIT_IDLE reset its budget. */
    private boolean advanceCleanupRecords(ServerLevel target, EvaluationManifest manifest, RuntimeState runtime,
                                          CleanupProgress progress, long now) {
        List<ChunkPos> chunks = chunkPositions(manifest);
        runtime.cleanupStage = CleanupRecovery.STAGE_WAIT_IDLE;
        if (!EvaluationStorageBridge.areChunksIdle(target, chunks)) {
            progress.phase(CleanupProgress.Phase.WAIT_IDLE, now);
            return false;
        }
        if (runtime.operation == Operation.NONE) {
            runtime.cleanupStage = CleanupRecovery.STAGE_DELETE_RECORDS;
            progress.phase(CleanupProgress.Phase.DELETE_RECORDS, now);
            runtime.operation = Operation.CLEANUP_DELETE;
            runtime.writeFuture = EvaluationStorageBridge.deleteRecords(target, chunks);
            return false;
        }
        if (runtime.operation == Operation.CLEANUP_DELETE) {
            runtime.cleanupStage = CleanupRecovery.STAGE_DELETE_RECORDS;
            progress.phase(CleanupProgress.Phase.DELETE_RECORDS, now);
            runtime.writeFuture.join(); // prepareCleanupAttempt already checked every owned future is settled.
            progress.advance(CleanupProgress.Phase.DELETE_RECORDS, 1, now);
            runtime.operation = Operation.CLEANUP_VERIFY;
            runtime.footprintIndex = 0;
            return false;
        }
        runtime.cleanupStage = CleanupRecovery.STAGE_VERIFY_EMPTY;
        if (runtime.footprintIndex < chunks.size()) {
            progress.phase(CleanupProgress.Phase.VERIFY_EMPTY, now);
            tickCleanupVerify(target, runtime, chunks.get(runtime.footprintIndex), progress, now);
            return false;
        }
        return true;
    }

    private void tickParallelCleaning(MinecraftServer server, EvaluationSavedData data,
                                      EvaluationSession session) {
        long now = cleanupTick(server);
        boolean allBranchesCleaned = true;
        for (EvaluationBranch branch : session.parallelBranches()) {
            EvaluationManifest manifest = branch.manifest();
            CleanupProgress progress = cleanupProgress(session, branch.branchId(), now);
            RuntimeState existing = runtimes.get(branch.branchId());
            if (branch.targetCleaned()) {
                // Completion was committed before this owner can be forgotten (also after a journal fence).
                if (!closeRuntime(branch.branchId())) allBranchesCleaned = false;
                finishCleanupTarget(session, branch.branchId(), manifest, now);
                continue;
            }
            allBranchesCleaned = false;
            if (!prepareCleanupAttempt(server, data, manifest, existing, now)) continue;
            try {
                ServerLevel target = server.getLevel(manifest.targetDimension());
                if (target == null) {
                    recordCleanupFailure(server, data, manifest, existing, now, CleanupRecovery.STAGE_PREPARE,
                            null, CleanupRecovery.REASON_MISSING_DIMENSION);
                    continue;
                }
                RuntimeState runtime = runtime(server, branch.branchId(), manifest);
                runtime.cleanupStage = CleanupRecovery.STAGE_REMOVE_TICKETS;
                if (!branch.ticketsRemoved()) {
                    progress.phase(CleanupProgress.Phase.REMOVE_TICKETS, now);
                    if (runtime.ticketRemoveCursor == null) {
                        runtime.ticketRemoveCursor = new EvaluationTicketManager.RemoveCursor();
                    }
                    boolean removed = runtime.ticketRemoveCursor.advance(target, manifest, true);
                    progress.advance(CleanupProgress.Phase.REMOVE_TICKETS,
                            runtime.ticketRemoveCursor.processedOperations(manifest.chunks().size()), now);
                    if (!removed) continue;
                    manifest.setTicketsAdded(false);
                    manifest.setTargetReady(false);
                    branch.setTicketsRemoved(true);
                    syncCriticalState(server, data);
                    continue;
                }
                runtime.cleanupStage = CleanupRecovery.STAGE_RELEASE_REFERENCES;
                if (!runtime.evaluationCleaned) {
                    progress.phase(CleanupProgress.Phase.RELEASE_REFERENCES, now);
                    EvaluationScheduler.cleanup(branch.branchId(), "branch:" + branch.branchId());
                    runtime.evaluationCleaned = true;
                    progress.advance(CleanupProgress.Phase.RELEASE_REFERENCES, 1, now);
                }
                if (manifest.targetWriteIntent() || session.cleanTargetOnCancel()) {
                    if (!advanceCleanupRecords(target, manifest, runtime, progress, now)) continue;
                }
                runtime.cleanupStage = CleanupRecovery.STAGE_FINALIZE;
                progress.phase(CleanupProgress.Phase.FINALIZE, now);
                if (!prepareRuntimeClose(branch.branchId())) continue;
                manifest.setTargetWriteIntent(false);
                for (EvaluationManifest.ChunkRecord chunk : manifest.chunks()) {
                    chunk.setPublishStatus(EvaluationManifest.PublishStatus.CLEANED);
                }
                branch.setTargetCleaned(true);
                branch.setPhase(EvaluationBranch.Phase.CLEANED);
                syncCriticalState(server, data);
                closeRuntime(branch.branchId());
                finishCleanupTarget(session, branch.branchId(), manifest, now);
            } catch (RuntimeException exception) {
                VirtualMachineErrors.rethrowIfPresent(exception);
                EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
                RuntimeState runtime = runtimes.get(branch.branchId());
                recordCleanupFailure(server, data, manifest, runtime, now,
                        runtime == null ? CleanupRecovery.STAGE_PREPARE : runtime.cleanupStage, exception, null);
                // Ordinary lane failures are contained here; later lanes still get their turn.
            }
        }
        if (!allBranchesCleaned) return;
        RuntimeState parent = runtimes.get(session.id());
        if (parent != null) {
            CleanupFutures.Observation shared = parent.observeIo();
            for (RuntimeException failure : shared.failures()) {
                EvaluationCriticalJournal.rethrowIfPersistenceFailure(failure);
            }
            // Parent only owns staging IO; branches can finish independently, but keep their structure
            // until shared staging has no pending/cancelled producer. A settled failure drains serially.
            if (!shared.settled()) return;
        }
        session.clearCleanTargetOnCancel();
        session.setParallelBranches(List.of());
        data.changed();
        syncCriticalState(server, data);
        // Parent runtime/staging remains owned until the following serial cleanup drains it as well.
        removeCleanupProgress(session.id());
    }

    private void markCleanupDrain(UUID id) {
        RuntimeState runtime = runtimes.get(id);
        if (runtime != null) runtime.drainingCleanup = true;
    }

    /** Read-only, done-only observation, including blocked/backoff targets and all five owned operations. */
    void observePendingFatalErrors() {
        for (RuntimeState runtime : runtimes.values()) runtime.observeIo();
    }

    boolean hasPendingCleanupIo(EvaluationSession session) {
        observePendingFatalErrors();
        RuntimeState parent = runtimes.get(session.id());
        if (parent != null && !parent.observeIo().settled()) return true;
        for (EvaluationBranch branch : session.parallelBranches()) {
            RuntimeState runtime = runtimes.get(branch.branchId());
            if (runtime != null && !runtime.observeIo().settled()) return true;
        }
        return false;
    }

    private boolean prepareCleanupAttempt(MinecraftServer server, EvaluationSavedData data,
                                          EvaluationManifest manifest, @Nullable RuntimeState runtime, long now) {
        CleanupRecovery recovery = manifest.cleanupRecovery();
        if (runtime != null) {
            CleanupFutures.Observation observation = runtime.observeIo();
            for (RuntimeException failure : observation.failures()) {
                EvaluationCriticalJournal.rethrowIfPersistenceFailure(failure);
            }
            if (observation.cancelled()) {
                if (!runtime.cleanupFailureAccounted && !recovery.blocked()) {
                    recordCleanupFailure(server, data, manifest, runtime, now, CleanupRecovery.STAGE_DRAIN_IO,
                            null, CleanupRecovery.REASON_CANCELLED);
                }
                return false;
            }
            if (observation.pending()) return false;
            if (runtime.cleanupFailureAccounted) {
                // A successful write or Manager's fence preceded this normal tick. Acknowledge once.
                runtime.clearOperation();
                runtime.footprintIndex = 0;
                runtime.cleanupFailureAccounted = false;
                runtime.drainingCleanup = false;
            } else {
                RuntimeException failure = observation.failure();
                if (failure != null) {
                    if (recovery.canAttempt(now)) {
                        recordCleanupFailure(server, data, manifest, runtime, now,
                                runtime.drainingCleanup ? CleanupRecovery.STAGE_DRAIN_IO
                                        : cleanupOperationStage(runtime), failure, null);
                    }
                    return false;
                }
                if (runtime.drainingCleanup || (runtime.operation != Operation.NONE
                        && runtime.operation != Operation.CLEANUP_DELETE
                        && runtime.operation != Operation.CLEANUP_VERIFY)) {
                    runtime.clearOperation();
                    runtime.footprintIndex = 0;
                    runtime.drainingCleanup = false;
                }
            }
        }
        if (now < 0 && !recovery.blocked()) {
            recordCleanupFailure(server, data, manifest, runtime, now, CleanupRecovery.STAGE_PREPARE,
                    null, CleanupRecovery.REASON_INVALID_CLOCK);
            return false;
        }
        return manifest.cleanupRecovery().canAttempt(now);
    }

    private static String cleanupOperationStage(RuntimeState runtime) {
        return switch (runtime.operation) {
            case CLEANUP_DELETE -> CleanupRecovery.STAGE_DELETE_RECORDS;
            case CLEANUP_VERIFY -> CleanupRecovery.STAGE_VERIFY_EMPTY;
            default -> CleanupRecovery.STAGE_DRAIN_IO;
        };
    }

    private void recordCleanupFailure(MinecraftServer server, EvaluationSavedData data, EvaluationManifest manifest,
                                      @Nullable RuntimeState runtime, long now, String stage,
                                      @Nullable RuntimeException failure, @Nullable String blockReason) {
        if (runtime != null && runtime.cleanupFailureAccounted) return;
        if (failure != null) {
            VirtualMachineErrors.rethrowIfPresent(failure);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(failure);
        }
        CleanupRecovery proposal = manifest.cleanupRecovery().copy();
        boolean changed;
        if (blockReason != null) {
            changed = proposal.blockUnexpected(stage, blockReason);
        } else if (failure instanceof CleanupVerificationFailure) {
            changed = proposal.recordVerificationFailure(now);
        } else if (failure != null && CleanupFutures.isIoFailure(failure)) {
            // The three canonical IO stages share this target's single attempt budget.
            String ioStage = CleanupRecovery.STAGE_VERIFY_EMPTY.equals(stage)
                    || CleanupRecovery.STAGE_DELETE_RECORDS.equals(stage) ? stage : CleanupRecovery.STAGE_DRAIN_IO;
            changed = proposal.recordIoFailure(now, ioStage);
        } else {
            changed = proposal.blockUnexpected(stage, CleanupRecovery.REASON_UNEXPECTED_FAILURE);
        }
        if (!changed) return;
        if (runtime != null) runtime.cleanupFailureAccounted = true;
        manifest.cleanupRecovery(proposal);
        data.changed();
        // Never clear the result or owner before this succeeds. The next normal tick performs the ack.
        syncCriticalState(server, data);
    }

    private static long cleanupTick(MinecraftServer server) {
        return server.overworld().getGameTime();
    }

    private CleanupProgress cleanupProgress(EvaluationSession session, UUID targetId, long now) {
        return cleanupProgress.computeIfAbsent(targetId, ignored -> new CleanupProgress(session.id(), now));
    }

    private void removeCleanupProgress(UUID sessionId) {
        cleanupProgress.values().removeIf(progress -> progress.sessionId().equals(sessionId));
    }

    private void finishCleanupTarget(EvaluationSession session, UUID targetId,
                                     EvaluationManifest manifest, long now) {
        CleanupProgress progress = cleanupProgress.get(targetId);
        if (progress != null && progress.complete(now)) {
            try {
                CreateCMPOR.LOGGER.info("清理目标完成 session={} target={} dim={} {}", session.id(),
                        targetId, manifest.targetDimension().location(), progress.summary(now));
            } catch (RuntimeException ignored) {
                VirtualMachineErrors.rethrowIfPresent(ignored);
                EvaluationCriticalJournal.rethrowIfPersistenceFailure(ignored);
                // A diagnostic logger failure must not replace cleanup's result.
            }
        }
    }

    private void reportCleanup(MinecraftServer server, EvaluationSession session) {
        if (session.state() != EvaluationSession.State.CLEANING) {
            return;
        }
        try {
            if (session.hasParallelBranches()) {
                for (EvaluationBranch branch : session.parallelBranches()) {
                    reportCleanupTarget(server, session, branch.branchId(), branch.manifest(), branch);
                }
            } else if (session.manifest() != null) {
                reportCleanupTarget(server, session, session.id(), session.manifest(), null);
            }
        } catch (RuntimeException ignored) {
            VirtualMachineErrors.rethrowIfPresent(ignored);
                EvaluationCriticalJournal.rethrowIfPersistenceFailure(ignored);
            // Best-effort diagnostics never drive cleanup, retries or persistence.
        }
    }

    private void reportCleanupTarget(MinecraftServer server, EvaluationSession session, UUID targetId,
                                     EvaluationManifest manifest, @Nullable EvaluationBranch branch) {
        long now = cleanupTick(server);
        CleanupProgress progress = cleanupProgress.get(targetId);
        // Gate before allocating chunk lists, probing tickets/players or building detail strings.
        if (progress == null || !progress.beginSample(now)) {
            return;
        }
        CleanupSample sample = cleanupSample(server, session, targetId, manifest, branch);
        if (sample.idleChunks() >= 0) {
            progress.advance(CleanupProgress.Phase.WAIT_IDLE, sample.idleChunks(), now);
        }
        String key = progress.phase() + ":" + sample.details();
        if (!progress.shouldReport(key, now)) {
            return;
        }
        if (progress.stalled(now)) {
            CreateCMPOR.LOGGER.warn("清理目标停滞（仅诊断，不强制恢复） session={} target={} dim={} {} | {}",
                    session.id(), targetId, manifest.targetDimension().location(),
                    progress.summary(now), sample.details());
        } else {
            CreateCMPOR.LOGGER.info("清理目标进度 session={} target={} dim={} {} | {}", session.id(), targetId,
                    manifest.targetDimension().location(), progress.summary(now), sample.details());
        }
    }

    private CleanupSample cleanupSample(MinecraftServer server, EvaluationSession session, UUID targetId,
                                        EvaluationManifest manifest, @Nullable EvaluationBranch branch) {
        try {
            RuntimeState runtime = runtimes.get(targetId);
            String runtimeState = runtime == null ? "runtime=unavailable" : "operation=" + runtime.operation
                    + ", verifyCursor=" + runtime.footprintIndex + "/" + manifest.chunks().size()
                    + ", deleteFuture=" + cleanupFutureState(runtime.writeFuture)
                    + ", verifyFuture=" + cleanupFutureState(runtime.storedFuture);
            String flags = ", ticketsRemoved=" + (branch != null ? branch.ticketsRemoved()
                    : runtime != null ? runtime.ticketsRemoved : "unknown(runtime_missing)")
                    + ", targetWriteIntent=" + manifest.targetWriteIntent()
                    + ", cleanTargetOnCancel=" + session.cleanTargetOnCancel()
                    + ", " + cleanupBudgetSummary(manifest);
            ServerLevel target = server.getLevel(manifest.targetDimension());
            if (target == null) {
                return new CleanupSample(-1, runtimeState + flags + ", probe=unknown(dimension_unavailable)");
            }
            List<ChunkPos> chunks = chunkPositions(manifest);
            var snapshot = EvaluationStorageBridge.cleanupSnapshot(target, chunks, manifest.sessionId());
            String players = EvaluationObservationManager.cleanupPlayerSummary(target, session, chunks);
            return new CleanupSample(chunks.size() - snapshot.nonIdleChunks(), runtimeState + flags
                    + ", remainingChunks=" + snapshot.nonIdleChunks() + "/" + chunks.size()
                    + ", remainingFingerprint=" + Long.toHexString(snapshot.remainingFingerprint())
                    + " | " + snapshot.details() + " | " + players);
        } catch (RuntimeException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            return new CleanupSample(-1, "probe=unknown(" + exception.getClass().getSimpleName() + ")");
        }
    }

    private static String cleanupBudgetSummary(EvaluationManifest manifest) {
        CleanupRecovery recovery = manifest.cleanupRecovery();
        return "failures=" + recovery.failures() + "/3, blocked=" + recovery.blocked()
                + ", retryNotBefore=" + recovery.retryNotBefore() + ", failureStage=" + recovery.stage()
                + ", failureReason=" + recovery.reason();
    }

    private static String cleanupFutureState(@Nullable CompletableFuture<?> future) {
        if (future == null) return "none";
        if (future.isCancelled()) return "cancelled";
        if (future.isCompletedExceptionally()) return "exceptional";
        return future.isDone() ? "done" : "pending";
    }

    /** Read-only summary: does not allocate runtime state, change timers or touch the journal. */
    public String cleanupSummary(MinecraftServer server, UUID sessionId) {
        long now = cleanupTick(server);
        long targets = 0;
        long stalled = 0;
        for (CleanupProgress progress : cleanupProgress.values()) {
            if (progress.sessionId().equals(sessionId)) {
                targets++;
                if (progress.stalled(now)) stalled++;
            }
        }
        return "清理诊断：目标=" + targets + "，停滞=" + stalled
                + "（" + CleanupProgress.REPORT_INTERVAL + " ticks 无新进展，仅告警）";
    }

    /** Explicit operator query; sampling does not update progress or periodic logging limits. */
    public List<String> cleanupDiagnostics(MinecraftServer server, EvaluationSession session) {
        if (!server.isSameThread()) return List.of("probe=unknown(not_server_thread)");
        if (session.state() != EvaluationSession.State.CLEANING) {
            return List.of("会话当前不是 CLEANING：" + session.state());
        }
        List<String> lines = new ArrayList<>();
        long now = cleanupTick(server);
        if (session.hasParallelBranches()) {
            for (EvaluationBranch branch : session.parallelBranches()) {
                appendCleanupDiagnostics(lines, server, session, branch.branchId(), branch.manifest(), branch, now);
            }
            appendSharedStagingDiagnostics(lines, session);
        } else if (session.manifest() != null) {
            appendCleanupDiagnostics(lines, server, session, session.id(), session.manifest(), null, now);
        } else {
            lines.add("probe=unknown(manifest_missing)");
        }
        return List.copyOf(lines);
    }

    /** Shared-owner status only: no joins, runtime creation, target lookup, or chunk/ticket probes. */
    private void appendSharedStagingDiagnostics(List<String> lines, EvaluationSession session) {
        RuntimeState parent = runtimes.get(session.id());
        EvaluationManifest manifest = session.manifest();
        boolean recoveryNeedsAttention = manifest != null && (manifest.cleanupRecovery().blocked()
                || manifest.cleanupRecovery().failures() != 0);
        boolean ioNeedsAttention = parent != null && (cleanupFutureNeedsAttention(parent.sourceFuture)
                || cleanupFutureNeedsAttention(parent.tagFuture) || cleanupFutureNeedsAttention(parent.storedFuture)
                || cleanupFutureNeedsAttention(parent.writeFuture) || cleanupFutureNeedsAttention(parent.auxiliaryWriteFuture));
        if (!recoveryNeedsAttention && !ioNeedsAttention) return;
        lines.add("sharedStagingOwner=" + session.id() + ", runtime=" + (parent == null ? "missing" : "present")
                + ", sourceFuture=" + cleanupFutureState(parent == null ? null : parent.sourceFuture)
                + ", tagFuture=" + cleanupFutureState(parent == null ? null : parent.tagFuture)
                + ", storedFuture=" + cleanupFutureState(parent == null ? null : parent.storedFuture)
                + ", writeFuture=" + cleanupFutureState(parent == null ? null : parent.writeFuture)
                + ", auxiliaryWriteFuture=" + cleanupFutureState(parent == null ? null : parent.auxiliaryWriteFuture)
                + " | " + (manifest == null ? "budget=unknown(manifest_missing)" : cleanupBudgetSummary(manifest)));
    }

    private static boolean cleanupFutureNeedsAttention(@Nullable CompletableFuture<?> future) {
        return future != null && (!future.isDone() || future.isCancelled() || future.isCompletedExceptionally());
    }

    private void appendCleanupDiagnostics(List<String> lines, MinecraftServer server,
                                           EvaluationSession session, UUID targetId, EvaluationManifest manifest,
                                           @Nullable EvaluationBranch branch, long now) {
        CleanupProgress progress = cleanupProgress.get(targetId);
        lines.add("target=" + targetId + ", dim=" + manifest.targetDimension().location() + " | "
                + (progress == null ? "progress=not_observed_yet" : progress.summary(now))
                + " | " + cleanupBudgetSummary(manifest));
        lines.add(cleanupSample(server, session, targetId, manifest, branch).details());
    }

    private record CleanupSample(int idleChunks, String details) { }

    private void tickCleanupVerify(ServerLevel target, RuntimeState runtime, ChunkPos pos,
                                   CleanupProgress progress, long now) {
        if (runtime.storedFuture == null) {
            runtime.chunk = pos;
            runtime.storedFuture = EvaluationStorageBridge.readStoredRecords(target, pos);
            return;
        }
        if (!runtime.storedFuture.isDone()) {
            return;
        }
        if (!runtime.storedFuture.join().allAbsent()) {
            progress.verificationFailed();
            throw new CleanupVerificationFailure();
        }
        runtime.footprintIndex++;
        progress.advance(CleanupProgress.Phase.VERIFY_EMPTY, runtime.footprintIndex, now);
        runtime.storedFuture = null;
    }

    private RuntimeState runtime(MinecraftServer server, EvaluationSession session) {
        return runtime(server, session.id(), requireManifest(session));
    }

    private RuntimeState runtime(MinecraftServer server, UUID key, EvaluationManifest manifest) {
        return runtimes.computeIfAbsent(key, ignored ->
                new RuntimeState(EvaluationStorageBridge.openStaging(server, manifest)));
    }

    /** 并行分支复用父会话 staging 句柄；分支 runtime 不拥有该句柄，closeRuntime 不会关闭它。 */
    private RuntimeState runtimeSharing(UUID key, RuntimeState source) {
        return runtimes.computeIfAbsent(key, ignored -> new RuntimeState(source.staging, false));
    }

    private boolean isQueueHead(EvaluationSavedData data, EvaluationSession session) {
        return data.sessions().stream()
                .filter(candidate -> candidate.state() == EvaluationSession.State.QUEUED)
                .findFirst().map(candidate -> candidate.id().equals(session.id())).orElse(false);
    }

    private int activeCount(EvaluationSavedData data) {
        // PUBLISHED 之后副本加载与克隆并发无关（由 ticket 维持），释放槽位让排队会话前进。
        // 并行分支的 PARALLEL_PREPARING/PARALLEL_PUBLISHING 仍在做与串行 PUBLISHING 同级的
        // 克隆/发布 IO，必须占用克隆槽；PARALLEL_PUBLISHED 起已全部发布完成，同样释放槽位。
        return (int) data.sessions().stream().filter(session -> switch (session.state()) {
            case STAGING_SOURCE, STAGING_WRITTEN, STAGING_VERIFIED,
                    RAILWAY_TRANSFER, PUBLISHING, CLEANING,
                    PARALLEL_PREPARING, PARALLEL_PUBLISHING -> true;
            default -> false;
        }).count();
    }

    private static boolean sameRoomChunks(EvaluationSession session, EvaluationManifest manifest) {
        List<Long> current = CompactMachines.roomChunks(session.roomCode()).stream()
                .map(ChunkPos::toLong).sorted().toList();
        List<Long> frozen = manifest.chunks().stream().map(chunk -> chunk.chunkPos().toLong())
                .sorted().toList();
        return current.equals(frozen);
    }

    private static List<ChunkPos> chunkPositions(EvaluationManifest manifest) {
        return manifest.chunks().stream().map(EvaluationManifest.ChunkRecord::chunkPos).toList();
    }

    private static EvaluationManifest requireManifest(EvaluationSession session) {
        EvaluationManifest manifest = session.manifest();
        if (manifest == null) {
            throw new IllegalStateException("Phase 4 会话缺少 manifest");
        }
        manifest.validate();
        return manifest;
    }

    private static EvaluationManifest.ChunkRecord requireChunk(EvaluationManifest manifest, ChunkPos pos) {
        EvaluationManifest.ChunkRecord record = manifest.chunk(pos);
        if (record == null) {
            throw new IllegalStateException("manifest 缺少区块：" + pos);
        }
        return record;
    }

    private static RoomInstance requireRoom(MinecraftServer server, EvaluationSession session) {
        return CompactMachines.room(server, session.roomCode()).orElseThrow(() ->
                new IllegalStateException("源房间不存在：" + session.roomCode()));
    }

    private static ServerLevel requireTarget(MinecraftServer server, EvaluationManifest manifest) {
        ServerLevel target = server.getLevel(manifest.targetDimension());
        if (target == null) {
            throw new IllegalStateException("目标维度未加载：" + manifest.targetDimension().location());
        }
        return target;
    }

    private static void validateStoredChunk(ChunkPos pos, CompoundTag tag) {
        if (tag.getInt("xPos") != pos.x || tag.getInt("zPos") != pos.z
                || !tag.contains("Status", net.minecraft.nbt.Tag.TAG_STRING)) {
            throw new IllegalStateException("区块 NBT 坐标或状态无效：" + pos);
        }
    }

    private static void syncCriticalState(MinecraftServer server, EvaluationSavedData data) {
        syncCritical(server, data);
    }

    static void syncCritical(MinecraftServer server, EvaluationSavedData data) {
        try {
            if (data.criticalSessions().isEmpty()) {
                EvaluationCriticalJournal.deleteIfEmpty(server, data);
            } else {
                EvaluationCriticalJournal.write(server, data);
            }
            server.overworld().getDataStorage().save();
        } catch (RuntimeException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            throw EvaluationCriticalJournal.writeFailure("无法提交评估关键状态", exception);
        }
    }

    private static void notifyOwner(MinecraftServer server, EvaluationSession session, Component message) {
        var owner = server.getPlayerList().getPlayer(session.owner());
        if (owner != null) {
            owner.displayClientMessage(message, false);
        }
    }

    /** 源区块 idle 复检失败探针：全量诊断进服务端日志，简短摘要发到发起人对话框。 */
    private void logSourceNotIdle(MinecraftServer server, EvaluationSession session,
                                  ServerLevel level, List<ChunkPos> chunks, String phase) {
        CreateCMPOR.LOGGER.warn("评估会话 {} 阶段 {}：源房间 {} 区块未保持卸载。诊断：\n{}",
                session.id(), phase, session.roomCode(),
                EvaluationStorageBridge.sourceIdleDiagnostics(level, chunks));
        notifyOwner(server, session, Component.literal(
                EvaluationStorageBridge.chatSourceIdleSummary(level, chunks, phase)));
    }

    /** continueOnSourceReloaded=true 时，首次（每会话）提示一次风险。 */
    private void warnSourceReloadForced(MinecraftServer server, EvaluationSession session) {
        if (!sourceReloadForcedWarned.add(session.id())) {
            return;
        }
        CreateCMPOR.LOGGER.warn("评估会话 {} 源区块复载，但 continueOnSourceReloaded=true：继续克隆（快照可能非严格冻结）",
                session.id());
        notifyOwner(server, session,
                Component.translatable("message.createcmpor.evaluation.source_reload_forced"));
    }

    /** 克隆进度日志的最小步长（每完成这么多区块才打一条日志；完成时必打一条）。 */
    private static final int CLONE_LOG_STEP = 8;
    /** 克隆进度日志水位：会话 → [上次打日志时的已校验数, 已发布数]（两阶段各自计步）。 */
    private static final java.util.Map<UUID, int[]> CLONE_LOGGED_WATERMARK =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 克隆进度上报。
     *
     * <p><b>日志降噪（0.3.50）</b>：原实现每完成一个区块就打一条 INFO——16 区块房间会刷出上百行，
     * 而 Minecraft 的日志写入是同步 I/O，高频写会拖慢 server tick（实测玩家侧明显卡顿）。
     * 现改为<b>每 {@link #CLONE_LOG_STEP} 个区块（或每 10%）打一条</b>，并在全部完成时补一条终态日志。
     *
     * <p><b>玩家 actionbar 提示保持实时</b>：它是网络包，开销远小于写日志，且玩家需要看到进度。
     */
    private static void notifyCloneProgress(MinecraftServer server, EvaluationSession session,
                                            EvaluationManifest manifest) {
        int total = manifest.chunks().size();
        int verified = (int) manifest.chunks().stream()
                .filter(chunk -> chunk.stagingStatus() == EvaluationManifest.StagingStatus.VERIFIED).count();
        int published = (int) manifest.chunks().stream()
                .filter(chunk -> chunk.publishStatus() == EvaluationManifest.PublishStatus.VERIFIED).count();

        // 日志：按"阶段水位"采样——校验与发布各自每跨过 step 个区块才打一条（整体完成时必打）。
        // 不要用 (x/step != (x-1)/step) 跨界判定：两阶段交替上升会反复跨同一 step（16 区块仍刷 18 行）；
        // 也不要只用 min(verified,published) 单一水位：会完全丢失"校验阶段"的进度可见性。
        int step = Math.max(CLONE_LOG_STEP, total / 10);
        int[] watermark = CLONE_LOGGED_WATERMARK.computeIfAbsent(session.id(), k -> new int[]{-1, -1});
        boolean allDone = verified >= total && published >= total;
        if (allDone || verified - watermark[0] >= step || published - watermark[1] >= step) {
            watermark[0] = verified;
            watermark[1] = published;
            CreateCMPOR.LOGGER.info("评估会话 {} 克隆进度：区块 {}/{} 已校验，{}/{} 已发布",
                    session.id(), verified, total, published, total);
        }

        // 玩家提示：保持实时（不降频）
        var owner = server.getPlayerList().getPlayer(session.owner());
        if (owner != null) {
            owner.displayClientMessage(Component.translatable(
                    "message.createcmpor.evaluation.clone_progress", verified, total, published), true);
        }
    }

    private void closeAllRuntimes() {
        observePendingFatalErrors();
        for (UUID id : new ArrayList<>(runtimes.keySet())) {
            if (!closeRuntime(id)) {
                throw new IllegalStateException("仍有未排空的评估 IO，不能关闭或遗失 staging owner");
            }
        }
        cleanupProgress.clear();
    }

    /** Close first, retain the owner in the map until its completion has been committed. */
    private boolean prepareRuntimeClose(UUID id) {
        RuntimeState runtime = runtimes.get(id);
        if (runtime == null) return true;
        observePendingFatalErrors();
        CleanupFutures.Observation own = runtime.observeIo();
        for (RuntimeException failure : own.failures()) {
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(failure);
        }
        if (!own.settled()) return false;
        if (own.failure() != null) throw own.failure();
        if (!runtime.ownsStaging || runtime.stagingClosed) return true;
        // Parallel branch runtimes borrow this handle. All their producers must be quiet as well.
        for (RuntimeState shared : runtimes.values()) {
            if (shared == runtime || shared.staging != runtime.staging) continue;
            CleanupFutures.Observation observed = shared.observeIo();
            for (RuntimeException failure : observed.failures()) {
                EvaluationCriticalJournal.rethrowIfPersistenceFailure(failure);
            }
            if (!observed.settled()) return false;
            if (observed.failure() != null) throw observed.failure();
        }
        try {
            runtime.staging.close();
            runtime.stagingClosed = true;
            return true;
        } catch (IOException exception) {
            VirtualMachineErrors.rethrowIfPresent(exception);
            EvaluationCriticalJournal.rethrowIfPersistenceFailure(exception);
            throw new IllegalStateException("无法关闭评估 staging", exception);
        }
    }

    private boolean closeRuntime(UUID id) {
        if (!prepareRuntimeClose(id)) return false;
        // No pending producer is abandoned; a failed close leaves this exact owner reachable.
        runtimes.remove(id);
        CLONE_LOGGED_WATERMARK.remove(id);
        if (id.equals(publishingSession)) publishingSession = null;
        return true;
    }

    private static final class CleanupVerificationFailure extends IllegalStateException {
        private CleanupVerificationFailure() {
            super("清理验空仍有记录");
        }
    }

    private enum Operation {
        NONE,
        STAGING_WRITE,
        STAGING_VERIFY,
        TARGET_CONFLICT_CHECK,
        TARGET_READ_STAGING,
        TARGET_WRITE,
        TARGET_VERIFY,
        CLEANUP_DELETE,
        CLEANUP_VERIFY
    }

    private record StagedSource(EvaluationStorageBridge.SourceChunk chunk, RuntimeException rejection) {}

    private static final class RuntimeState {
        private final ChunkStorage staging;
        /** 是否拥有 staging 句柄：父会话/独立 runtime=true；并行分支共享父句柄=false。 */
        private final boolean ownsStaging;
        private boolean stagingClosed;
        private boolean drainingCleanup;
        private boolean cleanupFailureAccounted;
        private String cleanupStage = CleanupRecovery.STAGE_DRAIN_IO;
        private final Map<ChunkPos, ListTag> sourceEntities = new LinkedHashMap<>();
        private final Map<ChunkPos, CompoundTag> sourcePoi = new LinkedHashMap<>();
        /** 探针：写 staging 时的源区块 tag（diff 排查摘要不一致）。 */
        private final Map<ChunkPos, CompoundTag> sourceTags = new LinkedHashMap<>();
        private Map<ChunkPos, List<CompoundTag>> rewrittenEntities = Map.of();
        /**
         * 精妙背包 UUID 映射（源 → 副本）。
         * 区块 NBT 改写发生在异步 IO 线程（{@code inspectSource}），故用并发 Map；
         * 服务端线程在全部区块就绪后做内容深拷贝并落到 manifest 持久化。
         */
        private final Map<UUID, UUID> backpackUuids = new java.util.concurrent.ConcurrentHashMap<>();
        private Operation operation = Operation.NONE;
        private ChunkPos chunk;
        private CompletableFuture<StagedSource> sourceFuture;
        private CompletableFuture<Optional<CompoundTag>> tagFuture;
        private CompletableFuture<EvaluationStorageBridge.StoredRecords> storedFuture;
        private CompletableFuture<Void> writeFuture;
        private CompletableFuture<Void> auxiliaryWriteFuture;
        private int footprintIndex;
        private boolean targetFlushed;
        private boolean ticketsRemoved;
        /**
         * 分批撤票游标（0.5.5）。非 null 且未 {@code finished()} 时，CLEANING 阶段每 tick
         * 只推进一批 ticket 撤销，撤完后才置 {@link #ticketsRemoved} 继续后续清理。
         * 目的：避免单 tick 内数百区块同时降级为 HIDDEN，触发
         * {@code PersistentEntitySectionManager.processUnloads} 里 fastutil 迭代器的
         * 缩容 rehash 越界（详见 {@code docs/58-*}）。
         */
        private EvaluationTicketManager.RemoveCursor ticketRemoveCursor;
        private boolean railwayCleaned;
        private boolean backpackCleaned;
        private boolean evaluationCleaned;

        private RuntimeState(ChunkStorage staging) {
            this(staging, true);
        }

        private RuntimeState(ChunkStorage staging, boolean ownsStaging) {
            this.staging = staging;
            this.ownsStaging = ownsStaging;
        }

        private CleanupFutures.Observation observeIo() {
            return CleanupFutures.inspect(sourceFuture, tagFuture, storedFuture, writeFuture, auxiliaryWriteFuture);
        }

        private void clearOperation() {
            CleanupFutures.Observation observed = observeIo();
            for (RuntimeException failure : observed.failures()) {
                EvaluationCriticalJournal.rethrowIfPersistenceFailure(failure);
            }
            if (!observed.settled()) {
                throw new IllegalStateException("不能遗失尚未静止的评估 IO");
            }
            if (observed.failure() != null && !cleanupFailureAccounted) throw observed.failure();
            operation = Operation.NONE;
            chunk = null;
            sourceFuture = null;
            tagFuture = null;
            storedFuture = null;
            writeFuture = null;
            auxiliaryWriteFuture = null;
        }
    }

    private static final class TargetConflictException extends RuntimeException {
        private TargetConflictException(String message) {
            super(message);
        }
    }
}
