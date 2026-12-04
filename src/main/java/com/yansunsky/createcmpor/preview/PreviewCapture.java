package com.yansunsky.createcmpor.preview;

import com.yansunsky.createcmpor.util.VirtualMachineErrors;

import com.yansunsky.createcmpor.Config;
import com.yansunsky.createcmpor.CreateCMPOR;
import com.simibubi.create.content.contraptions.AbstractContraptionEntity;
import net.minecraft.nbt.NbtUtils;
import com.simibubi.create.content.contraptions.ControlledContraptionEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 服务端侧「房间产线 → 微缩预览快照」采集器。
 *
 * <p>只在评估固化那一刻调用一次（此后源房间已卸载，无法回查）。采集分两遍：
 * <ol>
 *     <li><b>第一遍</b>遍历非空区段，同时精确取景并尝试记录原有方块。</li>
 *     <li>精确记录超预算时，才在取景框内使用原来的有界盒式降采样。</li>
 * </ol>
 *
 * <p><b>为什么必须"先取景再降采样"（用户 2026-09-29 实机反馈修正）</b>：
 * 45³ 房间里只在 10³ 范围内有建筑时，若先按 45³ 体积算步长（step=3）再取包围盒，
 * 10³ 的建筑会被压成 4³ 的糊块——细节全丢。先取包围盒再判步长，10³ = 1000 格 ≤ 上限，
 * 于是全分辨率保留细节，同时自动聚焦到有内容的区域。
 *
 * <p>降采样刻意不把空气计入票数：大房间里孤零零一台机器（周围全空）必须能被保留，
 * 否则"稀疏摆几个方块"的场景会整片消失。
 *
 * <p><b>v3 附带采集：每格转速</b>（"让微缩预览转起来"）。在第二遍的<b>同一次格遍历</b>里顺带读
 * {@link com.simibubi.create.content.kinetics.base.KineticBlockEntity#getTheoreticalSpeed()}：
 * <ul>
 *     <li>必须用 {@code getTheoreticalSpeed()} 而<b>不是</b> {@code getSpeed()}——后者在 overStressed
 *         或 {@code /tick freeze} 时静默返回 0，会把"在转但过载"的部件误采成静止；</li>
 *     <li>只记 {@code |speed| > }{@value PreviewSnapshot#SPEED_EPSILON} 的格，稀疏存；</li>
 *     <li>{@code Config#PREVIEW_ANIMATION_SECONDS} 为 0 时<b>完全不读转速</b>（快照里不写速度表，省带宽）；</li>
 *     <li><b>防御式兜底</b>：采集点位于停 IO 之后约 2 个相位，此时副本 kinetic 网络是否还保速
 *         <b>尚未实机确认</b>。因此"一格都没采到"只当静止处理（不报错、不崩），并打 INFO 便于实机定位。</li>
 * </ul>
 *
 * <p>任何失败（无房间、副本未加载、调色板超限、空房间、尺寸非法）都返回 {@code null}——
 * 预览是纯装饰，采集失败绝不允许影响固化的正确性。
 */
public final class PreviewCapture {

    /** 同时限制全精度代理和动力读取。 / Bounds exact proxy creation and kinetic lookups. */
    private static final int MAX_EXACT_BLOCK_ENTITIES = 4096;

    private PreviewCapture() {
    }

    /**
     * 从 {@code level} 的 {@code innerBounds} 区域采集预览快照。
     *
     * @param maxVolume 快照网格体积上限（降采样后不得超过）
     * @return 快照；无内容或超限时返回 {@code null}
     */
    public static PreviewSnapshot capture(ServerLevel level, AABB innerBounds, int maxVolume) {
        long started = System.nanoTime();
        BlockPos roomMin = BlockPos.containing(innerBounds.minX, innerBounds.minY, innerBounds.minZ);
        BlockPos maxExclusive = BlockPos.containing(innerBounds.maxX, innerBounds.maxY, innerBounds.maxZ);
        int roomWidth = maxExclusive.getX() - roomMin.getX();
        int roomHeight = maxExclusive.getY() - roomMin.getY();
        int roomDepth = maxExclusive.getZ() - roomMin.getZ();
        if (roomWidth <= 0 || roomHeight <= 0 || roomDepth <= 0 || maxVolume <= 0) {
            CreateCMPOR.LOGGER.warn("[预览] 房间内界或快照配额非法：{}x{}x{}，配额 {}", roomWidth, roomHeight, roomDepth, maxVolume);
            return null;
        }
        try {
            return captureLoaded(level, innerBounds, roomMin, maxExclusive, maxVolume, started);
        } catch (PreviewBlockSource.ScanLimit limit) {
            VirtualMachineErrors.rethrowIfPresent(limit);
            CreateCMPOR.LOGGER.warn("[预览] 房间 {}x{}x{} 超过采集预算（{}，{} ms），跳过预览",
                    roomWidth, roomHeight, roomDepth, limit.getMessage(), elapsedMillis(started));
            return null;
        }
    }

    private static PreviewSnapshot captureLoaded(ServerLevel level, AABB innerBounds, BlockPos roomMin,
                                                 BlockPos maxExclusive, int maxVolume, long started) {
        PreviewBlockSource source = new PreviewBlockSource(level, roomMin, maxExclusive);
        ContentBounds focus = new ContentBounds();
        int roomWidth = maxExclusive.getX() - roomMin.getX();
        int roomHeight = maxExclusive.getY() - roomMin.getY();
        int roomDepth = maxExclusive.getZ() - roomMin.getZ();
        boolean boundedRoom = Math.max(roomWidth, Math.max(roomHeight, roomDepth)) <= PreviewSnapshot.MAX_EXACT_SIDE;
        ExactCapture exact = boundedRoom && source.hasAllChunks() ? new ExactCapture(roomMin, roomWidth, roomHeight) : null;
        source.visit(roomMin.getX(), roomMin.getY(), roomMin.getZ(), maxExclusive.getX(), maxExclusive.getY(),
                maxExclusive.getZ(), (state, x0, y0, z0, x1, y1, z1) -> {
                    focus.include(state, x0, y0, z0, x1, y1, z1);
                    if (exact != null) exact.accept(state, x0, y0, z0, x1, y1, z1);
                });
        if (focus.minX == Integer.MAX_VALUE) {
            CreateCMPOR.LOGGER.info("[预览] 房间内没有可用方块，跳过预览");
            return null;
        }
        int focusWidth = focus.maxX - focus.minX;
        int focusHeight = focus.maxY - focus.minY;
        int focusDepth = focus.maxZ - focus.minZ;
        if (exact != null && exact.failure == null) {
            PreviewSnapshot result = exact.finish(level, innerBounds, focus, focusWidth, focusHeight, focusDepth);
            int payloadSize = result.encodedSize();
            int byteLimit = Math.min(PreviewSnapshot.MAX_EXACT_TAG_BYTES, Config.PREVIEW_SYNC_MAX_KB.get() * 1024);
            if (payloadSize <= byteLimit) {
                CreateCMPOR.LOGGER.info(
                        "[预览] 采集完成：房间 {}x{}x{} → 全精度 {}x{}x{}，非空气 {} 格，调色板 {} 种，实体 {} 只，{} 字节，耗时 {} ms",
                        roomWidth, roomHeight, roomDepth, focusWidth, focusHeight, focusDepth, result.nonAirCount(),
                        result.paletteSize(), result.entityCount(), payloadSize, elapsedMillis(started));
                return result;
            }
            exact.failure = "snapshot bytes " + payloadSize + " > " + byteLimit;
        }
        String reason = exact == null ? (boundedRoom ? "source chunks unavailable" : "room dimensions") : exact.failure;
        CreateCMPOR.LOGGER.info("[预览] 房间 {}x{}x{} 未保存全精度（{}），改用原有预览",
                roomWidth, roomHeight, roomDepth, reason);

        // 内容包围盒决定步长。二分查找最小可行步长，确保即使最低快照配额也不会被超过。
        int step = 1;
        int high = Math.max(focusWidth, Math.max(focusHeight, focusDepth));
        while (step < high) {
            int mid = step + (high - step) / 2;
            long sampled = (long) Math.ceilDiv(focusWidth, mid) * Math.ceilDiv(focusHeight, mid)
                    * Math.ceilDiv(focusDepth, mid);
            if (sampled <= maxVolume) {
                high = mid;
            } else {
                step = mid + 1;
            }
        }
        int width = Math.ceilDiv(focusWidth, step);
        int height = Math.ceilDiv(focusHeight, step);
        int depth = Math.ceilDiv(focusDepth, step);

        Map<BlockState, Integer> indexByState = new HashMap<>();
        List<BlockState> palette = new ArrayList<>();
        palette.add(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
        byte[] cells = new byte[width * height * depth];
        // 连通组表：只在全分辨率采集时有效（降采样后一格代表多方块，连通关系不再有意义）
        byte[] groups = step == 1 ? new byte[cells.length] : null;
        Map<BlockPos, Integer> groupIds = groups == null ? null : new HashMap<>();
        CellVotes votes = step > 1 ? new CellVotes() : null;
        BlockPos.MutableBlockPos sample = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos dominantPos = new BlockPos.MutableBlockPos();

        // v3：稀疏转速表。animationSeconds == 0 时**完全不读** BE（省服务端开销，快照也就不含速度表）。
        float animationSeconds = Config.PREVIEW_ANIMATION_SECONDS.get();
        boolean collectSpeed = animationSeconds > 0.0F;
        int[] speedIndices = new int[32];
        float[] speedValues = new float[32];
        int speedCount = 0;

        for (int z = 0; z < depth; z++) {
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int minX = focus.minX + x * step;
                    int minY = focus.minY + y * step;
                    int minZ = focus.minZ + z * step;
                    BlockState state;
                    if (votes == null) {
                        sample.set(minX, minY, minZ);
                        state = source.stateAt(minX, minY, minZ);
                    } else {
                        votes.clear();
                        source.visit(minX, minY, minZ, Math.min(minX + step, focus.maxX),
                                Math.min(minY + step, focus.maxY), Math.min(minZ + step, focus.maxZ), votes);
                        state = votes.dominantState(dominantPos);
                    }
                    if (state == null || state.isAir()) {
                        continue;
                    }
                    int linear = x + width * (y + height * z);
                    Integer index = indexByState.get(state);
                    if (index == null) {
                        if (palette.size() > PreviewSnapshot.MAX_PALETTE) {
                            CreateCMPOR.LOGGER.warn("[预览] 调色板超过 {} 种方块，跳过预览（房间方块种类过多）",
                                    PreviewSnapshot.MAX_PALETTE);
                            return null;
                        }
                        palette.add(state);
                        index = palette.size() - 1;
                        indexByState.put(state, index);
                    }
                    cells[linear] = index.byteValue();
                    if (groups != null && state.hasBlockEntity()) {
                        recordGroup(level, sample, groups, groupIds, linear);
                    }
                    if (collectSpeed && state.hasBlockEntity()) {
                        // 只有带方块实体的方块才可能有 kinetic BE —— 这一步把"每格一次 chunk 查表"
                        // 压缩到"每格一次 boolean 判断"，采集开销可忽略。
                        float speed = readKineticSpeed(level, step == 1 ? sample : dominantPos);
                        if (Math.abs(speed) > PreviewSnapshot.SPEED_EPSILON) {
                            if (speedCount == speedIndices.length) {
                                int grown = speedCount * 2;
                                speedIndices = Arrays.copyOf(speedIndices, grown);
                                speedValues = Arrays.copyOf(speedValues, grown);
                            }
                            speedIndices[speedCount] = linear;
                            speedValues[speedCount] = speed;
                            speedCount++;
                        }
                    }
                }
            }
        }

        int[] finalIndices = speedCount == 0 ? null : Arrays.copyOf(speedIndices, speedCount);
        float[] finalValues = speedCount == 0 ? null : Arrays.copyOf(speedValues, speedCount);
        // v4：实体表。取景原点 = 房间最小角 + 包围盒最小角（与 cells 同一坐标系），
        // 采到实体的坐标再按降采样步长折算——于是客户端在同一缩放变换下摆位即可。
        BlockPos focusOrigin = new BlockPos(focus.minX, focus.minY, focus.minZ);
        List<PreviewSnapshot.EntityRecord> entities =
                collectEntities(level, innerBounds, focusOrigin, step, width, height, depth);
        PreviewSnapshot result = new PreviewSnapshot(width, height, depth, palette, cells, groups,
                finalIndices, finalValues, speedCount == 0 ? 0.0F : animationSeconds, entities);
        if (result.nonAirCount() == 0) {
            CreateCMPOR.LOGGER.info("[预览] 房间内没有可用方块，跳过预览");
            return null;
        }
        CreateCMPOR.LOGGER.info(
                "[预览] 采集完成：房间 {}x{}x{} → 取景 {}x{}x{}（步长 {}）→ 快照 {}x{}x{}，非空气 {} 格，"
                        + "调色板 {} 种，实体 {} 只，约 {} 字节，耗时 {} ms",
                maxExclusive.getX() - roomMin.getX(), maxExclusive.getY() - roomMin.getY(),
                maxExclusive.getZ() - roomMin.getZ(), focusWidth, focusHeight, focusDepth, step,
                result.width(), result.height(), result.depth(), result.nonAirCount(),
                result.paletteSize(), result.entityCount(), result.encodedSize(), elapsedMillis(started));
        if (!collectSpeed) {
            CreateCMPOR.LOGGER.info("[预览] 动画已关闭（preview.factoryPreviewAnimationSeconds = 0），预览为静态，快照不含速度表");
        } else if (result.movingCount() == 0) {
            // 防御式兜底：不报错、不崩，只提示——采集点位于停 IO 之后约 2 个相位，
            // 届时评估副本的 kinetic 网络是否还保速**尚未实机确认**，这条日志就是实机定位入口。
            CreateCMPOR.LOGGER.info(
                    "[预览] 未采到转速（非空气 {} 格全部 getTheoreticalSpeed()≈0），预览保持静态。"
                            + "可能原因：房间内没有正在运转的传动部件，或停 IO 后副本 kinetic 网络已停转",
                    result.nonAirCount());
        } else {
            CreateCMPOR.LOGGER.info("[预览] 动态格 {}/{}（转速非零），动画周期 {} 秒（速度表每格约 5 字节）",
                    result.movingCount(), result.nonAirCount(), animationSeconds);
        }
        return result;
    }

    // ------------------------------------------------------------------
    // v4：实体表
    // ------------------------------------------------------------------

    /**
     * 普通实体/装置的<b>目标体积</b>与硬上限：全部来自配置（0.4.16 起可调），默认值 = 原硬编码行为。
     *
     * <p>为什么必须有上限：实体表是随工厂方块实体的 NBT 一起<b>落盘并同步给客户端</b>的。
     * 但"超限"不等于"丢弃实体"——0.4.8 的"超 3 KB 就丢"把一屋子牛全丢光了（实机），
     * 0.4.10 的"丢到装得下为止"又把装置的 {@code Axis} 丢掉了 ⇒ Create 静默不再旋转装置（实机）。
     * 现行策略：<b>只裁大键、保留小键、实在装不下（超过硬上限）才整只丢弃</b>。
     *
     * <p>硬上限记为"预算 × 4"：预算是"裁剪目标"，硬上限是"裁剪也救不回来"的兜底线。
     */
    private static int entityBudgetBytes() {
        return Config.PREVIEW_ENTITY_MAX_KB.get() * 1024;
    }

    private static int contraptionBudgetBytes() {
        return Config.PREVIEW_CONTRAPTION_MAX_KB.get() * 1024;
    }

    private static int entityHardLimitBytes() {
        return entityBudgetBytes() * 4;
    }

    private static int contraptionHardLimitBytes() {
        return contraptionBudgetBytes() * 4;
    }

    /**
     * 裁剪时直接删掉的键：都是<b>渲染无关</b>的大块数据（AI 记忆、属性修饰符、背包、运动状态）。
     * 外观必需标签（展示框的 {@code Item}/{@code Facing}、羊的 {@code Color}、
     * 村民的 {@code VillagerData}、盔甲架的 {@code Pose}、猫/狼/狐狸变体…）一律保留。
     */
    private static final List<String> ENTITY_STRIP_KEYS = List.of(
            "Motion", "UUID", "Attributes", "Brain", "Inventory", "EnderItems",
            "BrainMemories", "LastDeathLocation", "warden_spawn", "fall_distance");

    /**
     * 兜底逐键裁剪时<b>绝不动</b>的键：渲染必需（丢了会变成无形/白模/裸实体）。
     * 逐类型穷举"外观必需键"不现实（第三方实体），所以取"小名单保护 + 其余按体积从大到小丢"
     * ——外观键都很小，真正的大块数据（刷怪配置、持久化数据）会先被丢出去。
     */
    private static final List<String> NEVER_TRIM_KEYS = List.of(
            "id", "Item", "Facing", "ItemRotation", "Color", "Variant", "VillagerData", "Pose",
            "ShowArms", "NoBasePlate", "Small", "Sheared", "CollarColor", "Type", "BodyId",
            "Size", "Tame", "ChestedHorse", "Saddle", "HandItems", "ArmorItems", "SaddleItem",
            "DecorItem", "CatType", "FoxType", "Trusting", "Contraption", "Anchor", "Blocks",
            // 装置的结构性键：少一个就直接改变语义（Axis 没了 = 不转；Angle 没了 = 角度归零）
            "Axis", "Angle", "PrevAngle", "ControllerRelative", "Pos", "Rotation", "Stalled",
            "Initialized", "Passengers", "Seats", "Actors", "Superglue", "Interactors");

    /**
     * 采集实体表（v4）：枚举 {@code innerBounds} 内的实体，分两桶——普通实体与装置（contraption）。
     *
     * <p><b>玩家永远不采（源码确认）</b>：{@code AbstractClientPlayer} 的渲染依赖
     * {@code PlayerInfo}/皮肤，客户端没有可用的构造路径（{@code EntityType.create} 造不出来），
     * 房间里正常也不会站着玩家。
     *
     * <p><b>两桶的差异只有"体积上限 + 条数上限"</b>：装置的方块结构整个存在实体 NBT 里
     * （{@code Contraption} 复合），所以它的上限必须远大于普通实体（16 KB vs 3 KB），
     * 条数也要单独限制（一个房间挂 20 个轴承装置的话，快照会变成几十 KB）。
     *
     * <p><b>超限截断是确定性的</b>：按"到取景盒中心的距离"从近到远保留——
     * 与实体遍历顺序无关，同一个房间每次采到的都是同一批（否则快照指纹会随机抖动、反复重烘）。
     */
    private static List<PreviewSnapshot.EntityRecord> collectEntities(ServerLevel level, AABB innerBounds,
                                                                     BlockPos focusOrigin, int step,
                                                                     int width, int height, int depth) {
        int entityLimit = Config.PREVIEW_MAX_ENTITIES.get();
        int contraptionLimit = Config.PREVIEW_MAX_CONTRAPTIONS.get();
        if (entityLimit <= 0 && contraptionLimit <= 0) {
            return List.of();
        }
        List<Entity> plain = new ArrayList<>();
        List<Entity> contraptions = new ArrayList<>();
        int skippedPlayers = 0;
        try {
            for (Entity entity : level.getEntitiesOfClass(Entity.class, innerBounds)) {
                if (entity instanceof Player) {
                    skippedPlayers++;
                    continue;
                }
                if (entity instanceof AbstractContraptionEntity) {
                    contraptions.add(entity);
                    continue;
                }
                plain.add(entity);
            }
        } catch (Throwable error) {
            VirtualMachineErrors.rethrowIfPresent(error);
            // 实体采集失败只丢实体段：方块网格照常出预览（纯装饰，绝不影响固化）
            CreateCMPOR.LOGGER.warn("[预览] 实体枚举失败，本次快照不含实体", error);
            return List.of();
        }

        // 总量闸门（见 Config.PREVIEW_ENTITY_TABLE_MAX_KB 的注释：客户端读 NBT 有 2 MB 硬配额）
        int tableBudget = Config.PREVIEW_ENTITY_TABLE_MAX_KB.get() * 1024;
        int used = 0;
        int skippedByBudget = 0;
        List<PreviewSnapshot.EntityRecord> records = new ArrayList<>();
        if (contraptionLimit > 0 && !contraptions.isEmpty()) {
            records.addAll(pickNearest(contraptions, contraptionLimit, contraptionBudgetBytes(),
                    contraptionHardLimitBytes(), "Contraption",
                    focusOrigin, step, width, height, depth, "装置"));
        }
        if (entityLimit > 0 && !plain.isEmpty()) {
            records.addAll(pickNearest(plain, entityLimit, entityBudgetBytes(), entityHardLimitBytes(), null,
                    focusOrigin, step, width, height, depth, "实体"));
        }
        int animated = 0;
        float maxDeg = 0.0F;
        for (PreviewSnapshot.EntityRecord record : records) {
            if (record.animDegPerTick() != 0.0F) {
                animated++;
                maxDeg = Math.max(maxDeg, Math.abs(record.animDegPerTick()));
            }
        }
        if (animated > 0) {
            CreateCMPOR.LOGGER.info("[预览] 装置动画：{} 个装置带动画（最大角速度 {} 度/tick，口径 = 控制器转速 × 0.3）",
                    animated, String.format("%.3f", maxDeg));
        }
        // 装置排在前面（视觉主角），再普通实体；两桶都已是"从近到远"，所以这里丢的必然是最远的
        List<PreviewSnapshot.EntityRecord> budgeted = new ArrayList<>(records.size());
        for (PreviewSnapshot.EntityRecord record : records) {
            int cost = record.data().sizeInBytes() + 64;
            if (used + cost > tableBudget) {
                skippedByBudget++;
                continue;
            }
            used += cost;
            budgeted.add(record);
        }
        if (skippedByBudget > 0) {
            CreateCMPOR.LOGGER.info("[预览] 实体表总量闸门：跳过 {} 条（上限 {} KB，已用 {} KB）",
                    skippedByBudget, tableBudget / 1024, used / 1024);
        }
        records = budgeted;
        if (!records.isEmpty() || skippedPlayers > 0) {
            CreateCMPOR.LOGGER.info(
                    "[预览] 实体：采到 {} 条（房间内 普通 {} 只 / 装置 {} 个；跳过玩家 {} 只；上限 实体 {} / 装置 {}）",
                    records.size(), plain.size(), contraptions.size(), skippedPlayers, entityLimit, contraptionLimit);
        }
        return records;
    }

    /**
     * 一桶实体 → 记录列表：先转记录（取景盒外/读取失败的丢掉），再按"到取景盒中心的距离"
     * 从近到远排序、截断到 {@code limit}。排序键只依赖数据本身，因此结果可复现。
     *
     * @param budget    裁剪目标体积；超出即逐键裁剪（不是丢弃实体）
     * @param hardLimit 裁剪后仍超此值才丢弃实体
     * @param keepKey   逐键裁剪时永不动的大键（装置传 {@code "Contraption"}，普通实体传 {@code null}）
     */
    private static List<PreviewSnapshot.EntityRecord> pickNearest(List<Entity> bucket, int limit,
                                                                 int budget, int hardLimit, String keepKey,
                                                                 BlockPos focusOrigin, int step,
                                                                 int width, int height, int depth, String label) {
        List<PreviewSnapshot.EntityRecord> records = new ArrayList<>(bucket.size());
        List<Double> distanceSqr = new ArrayList<>(bucket.size());
        List<String> trimNotes = new ArrayList<>();
        int outOfFocus = 0;
        int tooLarge = 0;
        for (Entity entity : bucket) {
            PreviewSnapshot.EntityRecord record = toEntityRecord(entity, focusOrigin, step, width, height, depth);
            if (record == null) {
                outOfFocus++;
                continue;
            }
            int rawSize = record.data().sizeInBytes();
            if (rawSize > budget) {
                // 逐键裁剪：先复制一份可变副本，按"键体积从大到小"丢，直到装得下或没有可丢的键
                net.minecraft.nbt.CompoundTag trimmedData = record.data().copy();
                List<String> dropped = trimToBudget(trimmedData, budget, keepKey);
                if (!dropped.isEmpty()) {
                    record = new PreviewSnapshot.EntityRecord(record.type(), record.x(), record.y(), record.z(),
                            record.yaw(), record.pitch(), trimmedData, record.animDegPerTick());
                    if (trimNotes.size() < 4) {
                        trimNotes.add(String.format("%s %d→%d B 丢[%s]", record.type(), rawSize,
                                trimmedData.sizeInBytes(), String.join(",", dropped)));
                    }
                }
            }
            int warnBytes = Config.PREVIEW_BIG_ENTITY_WARN_KB.get() * 1024;
            if (record.data().sizeInBytes() > warnBytes && trimNotes.size() < 4) {
                trimNotes.add(String.format("%s %d B（超过 %d B，快照会明显变大；未丢弃）", record.type(),
                        record.data().sizeInBytes(), warnBytes));
            }
            if (record.data().sizeInBytes() > hardLimit) {
                tooLarge++;
                if (trimNotes.size() < 4) {
                    trimNotes.add(String.format("%s 裁剪后仍 %d B > %d B，丢弃", record.type(),
                            record.data().sizeInBytes(), hardLimit));
                }
                continue;
            }
            double dx = record.x() - (width - 1) / 2.0;
            double dy = record.y() - (height - 1) / 2.0;
            double dz = record.z() - (depth - 1) / 2.0;
            records.add(record);
            distanceSqr.add(dx * dx + dy * dy + dz * dz);
        }
        int dropped = 0;
        if (records.size() > limit) {
            List<Integer> index = new ArrayList<>(records.size());
            for (int i = 0; i < records.size(); i++) {
                index.add(i);
            }
            index.sort(Comparator.comparingDouble(distanceSqr::get));
            List<PreviewSnapshot.EntityRecord> kept = new ArrayList<>(limit);
            for (int i = 0; i < limit; i++) {
                kept.add(records.get(index.get(i)));
            }
            dropped = records.size() - limit;
            records = kept;
        }
        if (dropped > 0 || tooLarge > 0 || outOfFocus > 0 || !trimNotes.isEmpty()) {
            CreateCMPOR.LOGGER.info("[预览] {}：保留 {} 条（超条数丢弃 {}、超硬上限丢弃 {}、取景盒外/读取失败 {}）",
                    label, records.size(), dropped, tooLarge, outOfFocus);
        }
        for (String note : trimNotes) {
            // 取证用：直接告诉我们"到底哪个模组往实体上挂了多大的数据"
            CreateCMPOR.LOGGER.info("[预览] {} 体积裁剪：{}", label, note);
        }
        return records;
    }

    /**
     * 逐键裁剪到预算内：每次挑<b>当前最大的可丢键</b>丢掉，直到体积达标或没有可丢的键。
     *
     * <p>为什么按体积从大到小：外观/渲染必需的键都很小（几十字节），真正撑体积的是
     * 模组挂上去的大块数据（刷怪模板、持久化数据）。{@link #NEVER_TRIM_KEYS} 与
     * {@code keepKey} 是硬保护，绝不参与排序。
     *
     * @return 被丢掉的键明细（{@code 键名(体积B)}），供日志取证
     */
    private static List<String> trimToBudget(net.minecraft.nbt.CompoundTag data, int budget, String keepKey) {
        List<String> dropped = new ArrayList<>();
        for (int attempt = 0; attempt < 32 && data.sizeInBytes() > budget; attempt++) {
            String biggest = null;
            int biggestSize = 0;
            for (String key : data.getAllKeys()) {
                if (NEVER_TRIM_KEYS.contains(key) || key.equals(keepKey)) {
                    continue;
                }
                net.minecraft.nbt.Tag value = data.get(key);
                int size = value == null ? 0 : value.sizeInBytes();
                // 小于阈值的键一律不碰：结构性小键丢了会改语义，省下的字节却可忽略
                if (size < Config.PREVIEW_TRIM_MIN_KEY_KB.get() * 1024) {
                    continue;
                }
                if (size > biggestSize) {
                    biggestSize = size;
                    biggest = key;
                }
            }
            if (biggest == null || biggestSize <= 0) {
                break;
            }
            data.remove(biggest);
            dropped.add(biggest + "(" + biggestSize + "B)");
        }
        return dropped;
    }

    /**
     * 读"装置（contraption）的角速度"（度/tick，0 = 静止/不可动）。
     *
     * <h3>为什么只覆盖这一种装置</h3>
     * 装置的位姿由它的<b>控制器方块</b>驱动：机械轴承/风车轴承持续把转角推给
     * {@code ControlledContraptionEntity.setAngle(...)}（Create {@code MechanicalBearingBlockEntity:286}），
     * 所以"绕轴匀速转"这件事可以由客户端用 {@code angle = 基准角 + 时间 × 角速度} 复现。
     * 其余控制器做不到：绳索滑轮/电梯是<b>平移</b>、机械活塞/线性致动器是<b>平移</b>、
     * 发条轴承是<b>排程</b>（走走停停），龙门/列车车厢的位姿来自服务端网络同步。
     * 这些一律返回 0（保持静态），不猜。
     *
     * <h3>角速度怎么来（源码口径）</h3>
     * {@code MechanicalBearingBlockEntity.tick()}：{@code angle += convertToAngular(getSpeed())}
     * （{@code :265-266}），而 {@code convertToAngular(speed)} 就是 {@code speed * 3 / 10} 度/tick
     * ⇒ 本方法直接用控制器方块的 {@code getTheoreticalSpeed() × 0.3}，与转速表的采集口径一致。
     * 控制器坐标从实体 NBT 的 {@code ControllerRelative} 反推（Create 在实体里就是这么存的）。
     */
    private static float readContraptionAngularSpeed(Entity entity, CompoundTag data) {
        try {
            if (!(entity instanceof ControlledContraptionEntity)) {
                return 0.0F;
            }
            if (!data.contains("ControllerRelative", net.minecraft.nbt.Tag.TAG_INT_ARRAY)) {
                return 0.0F;
            }
            BlockPos controllerPos = NbtUtils.readBlockPos(data, "ControllerRelative")
                    .map(relative -> relative.offset(entity.blockPosition()))
                    .orElse(null);
            if (controllerPos == null) {
                return 0.0F;
            }
            if (!(entity.level().getBlockEntity(controllerPos)
                    instanceof com.simibubi.create.content.contraptions.bearing.MechanicalBearingBlockEntity bearing)) {
                return 0.0F;
            }
            float rpm = bearing.getTheoreticalSpeed();
            float degPerTick = rpm * 0.3F;
            return Math.abs(degPerTick) < 1.0E-4F ? 0.0F : degPerTick;
        } catch (Throwable error) {
            VirtualMachineErrors.rethrowIfPresent(error);
            CreateCMPOR.LOGGER.debug("[预览] 装置角速度读取失败：{}", entity.getType(), error);
            return 0.0F;
        }
    }

    /**
     * 诊断用（{@code /ccmpor preview entities}）：列出区域内每只实体的 NBT 体积与最大的几个键。
     *
     * <p>存在的理由：0.4.8 实机出现过"一屋子动物全部因超体积被丢"，而"到底哪个键把体积撑起来的"
     * 只有在有实体的服务端现场才读得到——这条命令把现场数据直接摊开，
     * 不必为了诊断去走一遍完整评估（60~120 秒）。判定口径与采集侧一致：跳过玩家、装置单独标注。
     */
    public static List<String> describeEntitySizes(net.minecraft.world.level.Level level, AABB bounds) {
        List<String> lines = new ArrayList<>();
        List<Entity> entities;
        try {
            entities = level.getEntitiesOfClass(Entity.class, bounds);
        } catch (Throwable error) {
            VirtualMachineErrors.rethrowIfPresent(error);
            lines.add("实体枚举失败：" + error);
            return lines;
        }
        lines.add("区域内实体 " + entities.size() + " 只");
        for (Entity entity : entities) {
            try {
                CompoundTag data = entity.saveWithoutId(new CompoundTag());
                int raw = data.sizeInBytes();
                boolean contraption = entity instanceof AbstractContraptionEntity;
                int budget = contraption ? contraptionBudgetBytes() : entityBudgetBytes();
                int hard = contraption ? contraptionHardLimitBytes() : entityHardLimitBytes();
                String verdict;
                if (entity instanceof Player) {
                    verdict = "（玩家，采集侧跳过）";
                } else if (raw <= budget) {
                    verdict = "（原样保留）";
                } else {
                    CompoundTag trimmed = data.copy();
                    List<String> dropped = trimToBudget(trimmed, budget, contraption ? "Contraption" : null);
                    verdict = "（裁剪后 " + trimmed.sizeInBytes() + " B，丢 " + dropped + "，硬上限 " + hard + " B）";
                }
                StringBuilder sb = new StringBuilder();
                sb.append(contraption ? "[装置] " : "").append(entity.getType()).append("  ").append(raw)
                        .append(" B  预算 ").append(budget).append(" B  ").append(verdict);
                List<Map.Entry<String, Integer>> sizes = new ArrayList<>();
                for (String key : data.getAllKeys()) {
                    net.minecraft.nbt.Tag value = data.get(key);
                    sizes.add(Map.entry(key, value == null ? 0 : value.sizeInBytes()));
                }
                sizes.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
                for (int i = 0; i < Math.min(5, sizes.size()); i++) {
                    sb.append("\n      ").append(sizes.get(i).getValue()).append(" B  ").append(sizes.get(i).getKey());
                }
                lines.add(sb.toString());
            } catch (Throwable error) {
                VirtualMachineErrors.rethrowIfPresent(error);
                lines.add(entity.getType() + " 读取失败：" + error);
            }
        }
        return lines;
    }

    /**
     * 单只实体 → 快照记录；坐标落在取景盒外或读取失败都返回 {@code null}。
     *
     * <p>坐标用<b>快照局部格坐标</b>（相对取景包围盒最小角、再按降采样步长折算），
     * 于是客户端在同一套 1/N 缩放变换下直接摆位即可。
     */
    private static PreviewSnapshot.EntityRecord toEntityRecord(Entity entity, BlockPos focusOrigin, int step,
                                                              int width, int height, int depth) {
        try {
            float x = (float) ((entity.getX() - focusOrigin.getX()) / step);
            float y = (float) ((entity.getY() - focusOrigin.getY()) / step);
            float z = (float) ((entity.getZ() - focusOrigin.getZ()) / step);
            if (x < 0.0F || y < 0.0F || z < 0.0F || x > width || y > height || z > depth) {
                return null;
            }
            CompoundTag data = entity.saveWithoutId(new CompoundTag());
            for (String key : ENTITY_STRIP_KEYS) {
                data.remove(key);
            }
            return new PreviewSnapshot.EntityRecord(EntityType.getKey(entity.getType()).toString(),
                    x, y, z, entity.getYRot(), entity.getXRot(), data,
                    readContraptionAngularSpeed(entity, data));
        } catch (Throwable error) {
            VirtualMachineErrors.rethrowIfPresent(error);
            // 单只实体失败不影响其余实体
            CreateCMPOR.LOGGER.debug("[预览] 实体采集失败：{}", entity.getType(), error);
            return null;
        }
    }

    /**
     * 读一格的转速（RPM，带符号）；不是 kinetic 方块或读取失败都返回 0。
     *
     * <p><b>必须用 {@code getTheoreticalSpeed()} 而不是 {@code getSpeed()}</b>：
     * {@code getSpeed()} 在 {@code overStressed} 或 {@code level.tickRateManager().isFrozen()} 时
     * 静默返回 0（Create {@code KineticBlockEntity:289-297}），而过载/冻结在评估副本里完全可能发生，
     * 会把"在转"的部件误采成静止。{@code getTheoreticalSpeed()} 直接返回原始 speed 字段。
     */
    private static float readKineticSpeed(ServerLevel level, BlockPos pos) {
        try {
            if (!(level.getBlockEntity(pos)
                    instanceof com.simibubi.create.content.kinetics.base.KineticBlockEntity kinetic)) {
                return 0.0F;
            }
            float speed = kinetic.getTheoreticalSpeed();
            return Float.isFinite(speed) ? speed : 0.0F;
        } catch (Throwable error) {
            VirtualMachineErrors.rethrowIfPresent(error);
            CreateCMPOR.LOGGER.debug("[预览] 读取转速失败：{}", pos, error);
            return 0.0F;
        }
    }

    /**
     * 记录该格所属的"多方块连通组"——同一控制器（{@code IMultiBlockEntityContainer.getController()}）的方块同组。
     *
     * <p>客户端烘焙时会按组号给代理 BE 注入同一个伪控制器坐标，使 Create 的
     * {@code ConnectivityHandler.isConnected}(实现是 `one.getController().equals(two.getController())`)
     * 判定为连通，从而让连通纹理（CTM）正确显示。快照本身不存 BE NBT，所以这里从源世界读真实控制器。
     */
    private static void recordGroup(ServerLevel level, BlockPos pos, byte[] groups,
                                    Map<BlockPos, Integer> groupIds, int cellIndex) {
        if (!(level.getBlockEntity(pos)
                instanceof com.simibubi.create.foundation.blockEntity.IMultiBlockEntityContainer container)) {
            return;
        }
        BlockPos controller = container.getController();
        if (controller == null) {
            return;
        }
        Integer group = groupIds.get(controller);
        if (group == null) {
            if (groupIds.size() >= PreviewSnapshot.MAX_GROUPS) {
                return;
            }
            group = groupIds.size() + 1;
            groupIds.put(controller, group);
        }
        groups[cellIndex] = group.byteValue();
    }

    private static double elapsedMillis(long started) {
        return (System.nanoTime() - started) / 1_000_000.0;
    }

    /** 第一次扫描同时收集原房线性格，存盘前按取景范围重排。 / Collects original cells on the focus pass. */
    private static final class ExactCapture {
        private final BlockPos roomMin;
        private final int roomWidth;
        private final int roomHeight;
        private final LongArrayList blocks = new LongArrayList();
        private final Map<BlockState, Integer> paletteIds = new HashMap<>();
        private final List<BlockState> palette = new ArrayList<>(List.of(Blocks.AIR.defaultBlockState()));
        private int blockEntities;
        private String failure;

        ExactCapture(BlockPos roomMin, int roomWidth, int roomHeight) {
            this.roomMin = roomMin;
            this.roomWidth = roomWidth;
            this.roomHeight = roomHeight;
        }

        void accept(BlockState state, int x0, int y0, int z0, int x1, int y1, int z1) {
            if (failure != null) return;
            int count = (x1 - x0) * (y1 - y0) * (z1 - z0);
            if (count > PreviewSnapshot.MAX_EXACT_BLOCKS - blocks.size()) {
                failure = "non-air block limit " + PreviewSnapshot.MAX_EXACT_BLOCKS;
                return;
            }
            if (state.hasBlockEntity()) {
                blockEntities += count;
                if (blockEntities > MAX_EXACT_BLOCK_ENTITIES) {
                    failure = "block entity limit " + MAX_EXACT_BLOCK_ENTITIES;
                    return;
                }
            }
            Integer id = paletteIds.get(state);
            if (id == null) {
                if (palette.size() > PreviewSnapshot.MAX_EXACT_PALETTE) {
                    failure = "palette limit " + PreviewSnapshot.MAX_EXACT_PALETTE;
                    return;
                }
                id = palette.size();
                palette.add(state);
                paletteIds.put(state, id);
            }
            for (int z = z0; z < z1; z++) {
                for (int y = y0; y < y1; y++) {
                    int row = roomWidth * (y - roomMin.getY() + roomHeight * (z - roomMin.getZ())) - roomMin.getX();
                    for (int x = x0; x < x1; x++) {
                        blocks.add(((long) (row + x) << Short.SIZE) | id);
                    }
                }
            }
        }

        PreviewSnapshot finish(ServerLevel level, AABB bounds, ContentBounds focus, int width, int height, int depth) {
            int count = blocks.size();
            long[] sorted = blocks.elements();
            Arrays.sort(sorted, 0, count);
            int[] positions = new int[count];
            short[] states = new short[count];
            byte[] groups = blockEntities == 0 ? null : new byte[count];
            Map<BlockPos, Integer> groupIds = new HashMap<>();
            float animationSeconds = Config.PREVIEW_ANIMATION_SECONDS.get();
            int[] speedIndices = animationSeconds > 0 ? new int[blockEntities] : new int[0];
            float[] speedValues = new float[speedIndices.length];
            int moving = 0;
            BlockPos origin = new BlockPos(focus.minX, focus.minY, focus.minZ);
            BlockPos offset = origin.subtract(roomMin);
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            for (int i = 0; i < count; i++) {
                long cell = sorted[i];
                int linear = (int) (cell >>> Short.SIZE);
                int x = linear % roomWidth;
                int yz = linear / roomWidth;
                int y = yz % roomHeight;
                int z = yz / roomHeight;
                int cropIndex = x - offset.getX() + width * (y - offset.getY() + height * (z - offset.getZ()));
                positions[i] = cropIndex;
                states[i] = (short) cell;
                if (groups != null && palette.get(Short.toUnsignedInt(states[i])).hasBlockEntity()) {
                    pos.set(roomMin.getX() + x, roomMin.getY() + y, roomMin.getZ() + z);
                    recordGroup(level, pos, groups, groupIds, i);
                    if (animationSeconds > 0) {
                        float speed = readKineticSpeed(level, pos);
                        if (Math.abs(speed) > PreviewSnapshot.SPEED_EPSILON) {
                            speedIndices[moving] = cropIndex;
                            speedValues[moving++] = speed;
                        }
                    }
                }
            }
            var entities = collectEntities(level, bounds, origin, 1, width, height, depth);
            return PreviewSnapshot.exact(width, height, depth, offset, palette, positions, states,
                    groupIds.isEmpty() ? null : groups, Arrays.copyOf(speedIndices, moving),
                    Arrays.copyOf(speedValues, moving), moving == 0 ? 0 : animationSeconds, entities);
        }
    }

    private static final class ContentBounds {
        private int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        private int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;

        void include(BlockState state, int x0, int y0, int z0, int x1, int y1, int z1) {
            minX = Math.min(minX, x0);
            minY = Math.min(minY, y0);
            minZ = Math.min(minZ, z0);
            maxX = Math.max(maxX, x1);
            maxY = Math.max(maxY, y1);
            maxZ = Math.max(maxZ, z1);
        }
    }

    /** 合并同材质方块的票数，保留代表格以读取转速。空气从不投票。 */
    private static final class CellVotes implements PreviewBlockSource.BoxVisitor {
        private final Map<BlockState, Vote> counts = new HashMap<>();

        void clear() {
            counts.clear();
        }

        @Override
        public void accept(BlockState state, int x0, int y0, int z0, int x1, int y1, int z1) {
            Vote vote = counts.get(state);
            if (vote == null) {
                vote = new Vote(x0, y0, z0);
                counts.put(state, vote);
            } else if (vote.isAfter(x0, y0, z0)) {
                vote.x = x0;
                vote.y = y0;
                vote.z = z0;
            }
            vote.count += (x1 - x0) * (y1 - y0) * (z1 - z0);
        }

        BlockState dominantState(BlockPos.MutableBlockPos pos) {
            BlockState state = null;
            Vote best = null;
            for (var entry : counts.entrySet()) {
                Vote vote = entry.getValue();
                if (best == null || vote.count > best.count
                        || vote.count == best.count && best.isAfter(vote.x, vote.y, vote.z)) {
                    state = entry.getKey();
                    best = vote;
                }
            }
            if (best != null) {
                pos.set(best.x, best.y, best.z);
            }
            return state;
        }
    }

    private static final class Vote {
        int x, y, z, count;

        Vote(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        boolean isAfter(int x, int y, int z) {
            return this.z > z || this.z == z && (this.y > y || this.y == y && this.x > x);
        }
    }

    /** 供调试命令使用：把调色板前若干项格式化成"方块 ×数量"的可读文本。 */
    public static List<String> describePalette(PreviewSnapshot snapshot, int limit) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (int i = 0; i < snapshot.volume(); i++) {
            BlockState state = snapshot.stateAt(i);
            if (state == null) {
                continue;
            }
            counts.merge(state.toString(), 1, Integer::sum);
        }
        List<String> lines = new ArrayList<>();
        counts.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .limit(limit)
                .forEach(entry -> lines.add(entry.getKey() + " ×" + entry.getValue()));
        return lines;
    }
}
