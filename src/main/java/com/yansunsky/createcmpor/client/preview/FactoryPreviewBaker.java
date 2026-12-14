package com.yansunsky.createcmpor.client.preview;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.simibubi.create.content.kinetics.base.KineticBlockEntityVisual;
import com.simibubi.create.content.kinetics.steamEngine.SteamEngineBlock;
import com.simibubi.create.content.processing.burner.BlazeBurnerBlock;
import com.simibubi.create.foundation.blockEntity.IMultiBlockEntityContainer;
import com.simibubi.create.foundation.blockEntity.SmartBlockEntity;
import com.simibubi.create.foundation.virtualWorld.VirtualRenderWorld;
import com.yansunsky.createcmpor.CreateCMPOR;
import com.yansunsky.createcmpor.preview.PreviewDetail;
import com.yansunsky.createcmpor.preview.PreviewSnapshot;
import net.createmod.catnip.render.ShadedBlockSbbBuilder;
import net.createmod.catnip.render.SuperByteBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.data.ModelData;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 微缩预览的烘焙器：把 {@link PreviewSnapshot} 烘成逐 {@link RenderType} 的顶点缓冲。
 *
 * <p><b>与方块实体无关</b>：签名只有 {@code (源 Level, 快照)}，方块侧传工厂所在世界，
 * 将来的手持物品预览传客户端当前世界——因此物品侧才能复用同一条烘焙路径。
 *
 * <p>流程（0.4.0 原逻辑逐字迁移，仅去掉光照）：
 * <ol>
 *     <li>建一个 Create 的 {@link VirtualRenderWorld} 子类当"微型世界"，把快照里的方块写进去；</li>
 *     <li>为 {@code hasBlockEntity} 的格子造代理 BE（连通组走 {@code markVirtual} + 伪控制器）；</li>
 *     <li>逐 {@code RenderType.chunkBufferLayers()} 用 {@link ShadedBlockSbbBuilder}
 *         + {@link ModelBlockRenderer#tesselateBlock} 烘一次；</li>
 *     <li>任何异常都吞掉并返回 {@code null}——渲染失败绝不能让游戏崩溃（BER 里的异常会直接崩客户端）。</li>
 * </ol>
 *
 * <p><b>光照不在这里烘</b>：不再调用 {@code world.setExternalLight(light)} /
 * {@code resetExternalLight()}。光照改由 {@link PreviewRender} 在渲染期施加，理由与实测语义见该类的注释。
 */
public final class FactoryPreviewBaker {

    private FactoryPreviewBaker() {
    }

    /** 每次最多处理的已存格数。 / Bounds work in one render-frame slice. */
    private static final int CELLS_PER_SLICE = 1024;
    /** 渲染线程的软预算；单个方块模型和缓冲收尾不可中断。 / Soft budget, excluding indivisible operations. */
    private static final long SLICE_NS = 2_500_000L;
    /** 大快照的顶点缓冲总四边形上限。 / Bounds retained geometry across layers. */
    private static final int MAX_EXACT_QUADS = 1_000_000;
    /** 单次烘焙收集的方块实体渲染器顶点总预算（所有格子、所有 RenderType 共享）。 */
    private static final int MAX_BER_VERTICES = 262_144;

    /** 单个快照拥有自己的缓冲，每帧推进，不跨帧持有全局渲染缓存。
     *  A resumable bake owns its buffers and never holds the model renderer cache between frames. */
    public static final class Job implements AutoCloseable {
        private final Level sourceLevel;
        private final PreviewDetail detail;
        private final int maxQuads = MAX_EXACT_QUADS;
        private PreviewSnapshot snapshot;
        private PreviewDetail.Sampling sampling;
        private VirtualRenderWorld world;
        private final BlockRenderDispatcher dispatcher = Minecraft.getInstance().getBlockRenderer();
        private final BlockEntityRenderDispatcher blockEntityDispatcher =
                Minecraft.getInstance().getBlockEntityRenderDispatcher();
        private final BakedModel missingModel = Minecraft.getInstance().getModelManager().getMissingModel();
        private final RandomSource random = RandomSource.create();
        private final PoseStack pose = new PoseStack();
        private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        private final List<RenderType> renderTypes = RenderType.chunkBufferLayers();
        private final LayerBuilder[] builders = new LayerBuilder[renderTypes.size()];
        private final Map<RenderType, SuperByteBuffer> layers = new LinkedHashMap<>();
        private final List<PreviewBerLayer> berLayers = new ArrayList<>();
        private final List<PreviewSteamEngine> steamEngines = new ArrayList<>();
        private final List<PreviewBlazeBurner> blazeBurners = new ArrayList<>();
        private int cursor;
        private boolean worldReady;
        private int finishLayer;
        private int skipped;
        private int proxies;
        private int slices;
        private int quads;
        private int berVertices;
        private boolean finished;
        private PreviewBaked result;

        public Job(Level sourceLevel, PreviewSnapshot snapshot, PreviewDetail detail) {
            this.sourceLevel = sourceLevel;
            this.detail = detail;
            this.snapshot = snapshot;
            if (snapshot.volume() > detail.volumeLimit()) sampling = detail.prepare(snapshot);
        }

        public PreviewBaked result() {
            return result;
        }

        public boolean advance() {
            if (finished) return true;
            if (sampling != null) {
                // Sampling touches no models and can cheaply cover more source cells than one geometry slice.
                if (sampling.advance(8192)) {
                    snapshot = sampling.result();
                    sampling = null;
                }
                return false;
            }
            long started = System.nanoTime();
            if (world == null) {
                int height = Math.ceilDiv(snapshot.height(), 16) * 16;
                world = new NonVisualVirtualWorld(sourceLevel, 0, height, BlockPos.ZERO, () -> {});
            }
            slices++;
            int available = snapshot.storedCellCount() - cursor;
            int count = Math.min(CELLS_PER_SLICE, available);
            if (!worldReady) {
                for (int i = 0; i < count; i++) {
                    installCell(cursor++);
                    if ((i & 31) == 31 && System.nanoTime() - started >= SLICE_NS) break;
                }
                if (cursor == snapshot.storedCellCount()) {
                    worldReady = true;
                    cursor = 0;
                }
                return false;
            }
            if (available > 0) {
                ModelBlockRenderer.enableCaching();
                try {
                    for (int i = 0; i < count; i++) {
                        bakeCell(cursor++);
                        if ((i & 31) == 31 && System.nanoTime() - started >= SLICE_NS) break;
                    }
                } finally {
                    ModelBlockRenderer.clearCache();
                }
                return false;
            }
            while (finishLayer < builders.length) {
                int slot = finishLayer++;
                LayerBuilder builder = builders[slot];
                if (builder == null) continue;
                SuperByteBuffer buffer = builder.end();
                builder.close();
                builders[slot] = null;
                if (buffer != null && !buffer.isEmpty()) layers.put(renderTypes.get(slot), buffer);
                return false;
            }
            finish();
            finished = true;
            return true;
        }

        private void position(int linear) {
            int width = snapshot.width();
            int height = snapshot.height();
            pos.set(linear % width, (linear / width) % height, linear / (width * height));
        }

        private void installCell(int ordinal) {
            int paletteId = snapshot.storedPaletteIndex(ordinal);
            if (paletteId == 0) return;
            BlockState state = snapshot.palette().get(paletteId);
            position(snapshot.storedCellIndex(ordinal));
            world.setBlock(pos, state, 2);
            if (!state.hasBlockEntity() || !(state.getBlock() instanceof EntityBlock entityBlock)) return;
            try {
                BlockEntity proxy = entityBlock.newBlockEntity(pos, state);
                if (proxy == null) return;
                proxy.setLevel(world);
                proxy.setBlockState(state);
                world.setBlockEntity(proxy);
                int group = snapshot.storedGroup(ordinal);
                if (group > 0 && proxy instanceof IMultiBlockEntityContainer container) {
                    // 客户端代理必须标记为虚拟，才能设置控制器。 / Virtual proxies accept controller changes.
                    if (proxy instanceof SmartBlockEntity smart) smart.markVirtual();
                    container.setController(PreviewSnapshot.syntheticController(group));
                }
                proxies++;
            } catch (Throwable error) {
                com.yansunsky.createcmpor.util.VirtualMachineErrors.rethrowIfPresent(error);
                CreateCMPOR.LOGGER.debug("[预览] 代理方块实体创建失败：{}", state, error);
            }
        }

        private void bakeCell(int ordinal) {
            int paletteId = snapshot.storedPaletteIndex(ordinal);
            if (paletteId == 0) return;
            BlockState state = snapshot.palette().get(paletteId);
            int linear = snapshot.storedCellIndex(ordinal);
            PreviewDynamicParts.Rotation rotation = PreviewDynamicParts.resolve(state);
            if (rotation != null && rotation.replacesStatic() && snapshot.isMoving(linear)) return;
            position(linear);
            if (state.getBlock() instanceof SteamEngineBlock) {
                PreviewSteamEngine engine = PreviewSteamEngine.capture(world, snapshot, pos, state, speedScale(snapshot));
                if (engine != null) {
                    steamEngines.add(engine);
                }
            }
            if (state.getBlock() instanceof BlazeBurnerBlock) {
                PreviewBlazeBurner burner = PreviewBlazeBurner.capture(world, pos, state);
                if (burner != null) {
                    blazeBurners.add(burner);
                }
            }
            BakedModel model = dispatcher.getBlockModel(state);
            if (model == missingModel) {
                skipped++;
                return;
            }
            ModelData modelData = model.getModelData(world, pos, state, world.getModelData(pos));
            // 连通信息不存在时使用原始四边形。 / Use ordinary quads if no connectivity is available.
            if (model instanceof com.simibubi.create.foundation.block.connected.CTModel
                    && snapshot.storedGroup(ordinal) == 0) modelData = ModelData.EMPTY;
            long seed = state.getSeed(pos);
            random.setSeed(seed);
            var supportedLayers = model.getRenderTypes(state, random, modelData);
            int quadsBefore = quads;
            pose.pushPose();
            try {
                pose.translate(pos.getX(), pos.getY(), pos.getZ());
                for (int i = 0; i < renderTypes.size(); i++) {
                    RenderType layer = renderTypes.get(i);
                    if (!supportedLayers.contains(layer)) continue;
                    LayerBuilder builder = builders[i];
                    if (builder == null) {
                        builder = new LayerBuilder(this);
                        builders[i] = builder;
                        builder.begin();
                    }
                    dispatcher.getModelRenderer().tesselateBlock(world, model, state, pos, pose, builder, true,
                            random, seed, OverlayTexture.NO_OVERLAY, modelData, layer);
                }
            } finally {
                pose.popPose();
            }
            // 没有任何静态四边形 → 该格外观完全由 BER 绘制（箱子、告示牌、床等），在烘焙期收集一次输出。
            // 已有静态几何的格子不调 BER，避免把 Create 等机型的静态模型与实体渲染器叠加。
            if (quads == quadsBefore) captureBlockEntity(state);
        }

        /** 把当前格代理方块实体的渲染器输出收集成顶点层；失败只丢弃这一格，不影响静态层或其它格。 */
        private void captureBlockEntity(BlockState state) {
            if (!state.hasBlockEntity()) return;
            // 蒸汽引擎与烈焰人已有专门的动态预览路径，不能再烘一份静态副本。
            if (state.getBlock() instanceof SteamEngineBlock || state.getBlock() instanceof BlazeBurnerBlock) return;
            int remaining = MAX_BER_VERTICES - berVertices;
            if (remaining <= 0) return;
            BlockPos capturePos = pos.immutable();
            BlockEntity proxy = world.getBlockEntity(capturePos);
            if (proxy == null) return;
            PoseStack capturePose = new PoseStack();
            capturePose.translate(capturePos.getX(), capturePos.getY(), capturePos.getZ());
            PreviewBerCapture capture = new PreviewBerCapture(remaining);
            try {
                blockEntityDispatcher.renderItem(proxy, capturePose, capture, 0, OverlayTexture.NO_OVERLAY);
                List<PreviewBerLayer> captured = capture.finish();
                if (!captured.isEmpty()) {
                    berLayers.addAll(captured);
                    berVertices += capture.vertexCount();
                }
            } catch (Throwable error) {
                com.yansunsky.createcmpor.util.VirtualMachineErrors.rethrowIfPresent(error);
                CreateCMPOR.LOGGER.debug("[预览] 方块实体渲染器烘焙失败：{} @({},{},{})", state,
                        capturePos.getX(), capturePos.getY(), capturePos.getZ(), error);
            }
        }

        private void finish() {
            var dynamicCells = buildDynamicCells(snapshot);
            PreviewEntityScene entityScene = snapshot.entities().isEmpty() ? PreviewEntityScene.EMPTY
                    : PreviewEntityScene.build(world, snapshot.entities(), speedScale(snapshot));
            if (detail == PreviewDetail.FULL || skipped > 0 || layers.isEmpty()) {
                CreateCMPOR.LOGGER.info("[预览] 烘焙完成：{}网格 {}x{}x{}，静态图层 {} 个，方块实体图层 {} 个（{} 顶点），"
                                + "代理 BE {} 个，跳过 {} 格（非空气 {} 格，{} 个四边形，{} 批）",
                        detail.name() + " ", snapshot.width(), snapshot.height(), snapshot.depth(),
                        layers.size(), berLayers.size(), berVertices, proxies, skipped, snapshot.nonAirCount(), quads,
                        slices);
            }
            if (!layers.isEmpty() || !berLayers.isEmpty() || !dynamicCells.isEmpty() || !steamEngines.isEmpty()
                    || !blazeBurners.isEmpty() || !entityScene.isEmpty()) {
                result = new PreviewBaked(snapshot, PreviewBaked.contentHash(snapshot), layers, berLayers,
                        dynamicCells, steamEngines, blazeBurners, entityScene);
            }
        }

        @Override
        public void close() {
            for (LayerBuilder builder : builders) {
                if (builder != null) builder.close();
            }
        }
    }

    /** Catnip 默认使用一个全局临时缓冲。 / Use a private buffer across render slices and layers. */
    private static final class LayerBuilder extends ShadedBlockSbbBuilder implements AutoCloseable {
        private final Job job;
        private final ByteBufferBuilder bytes = new ByteBufferBuilder(512);

        LayerBuilder(Job job) {
            this.job = job;
        }

        @Override
        public void begin() {
            bufferBuilder = new BufferBuilder(bytes, VertexFormat.Mode.QUADS, DefaultVertexFormat.BLOCK);
            shadeSwapVertices.clear();
            currentShade = true;
        }

        private void countQuad() {
            if (++job.quads > job.maxQuads) {
                throw new IllegalStateException("preview quad budget exceeded");
            }
        }

        @Override
        public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float red, float green, float blue, float alpha,
                                int light, int overlay) {
            countQuad();
            super.putBulkData(pose, quad, red, green, blue, alpha, light, overlay);
        }

        @Override
        public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float red, float green,
                                float blue, float alpha, int[] lights, int overlay, boolean readExistingColor) {
            countQuad();
            super.putBulkData(pose, quad, brightness, red, green, blue, alpha, lights, overlay, readExistingColor);
        }

        @Override
        public void close() {
            bytes.close();
        }
    }

    /**
     * 关掉 Flywheel 参与的虚拟世界。
     *
     * <p>{@code VirtualRenderWorld} 实现 {@code VisualizationLevel} 且默认返回 true；Flywheel 见到它就会
     * 认为"这个 level 由我接管"，而它实际并不接管 → Create 各渲染器集体早退 → 微缩内容整块消失且零报错。
     * 覆写成 false 才能逼 Create 走 legacy BER 路径。
     */
    private static final class NonVisualVirtualWorld extends VirtualRenderWorld {
        private NonVisualVirtualWorld(Level level, int minBuildHeight, int height, Vec3i biomeOffset,
                                      Runnable onBlockUpdated) {
            super(level, minBuildHeight, height, biomeOffset, onBlockUpdated);
        }

        @Override
        public boolean supportsVisualization() {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 动态格（第一期 A1：纯旋转）
    // ------------------------------------------------------------------

    /**
     * 整表速度缩放系数 {@code k}：把"全表最大 |转速|"缩放到 {@code 60 / 动画秒数} RPM。
     *
     * <p>为什么要缩放（报告 §2.5 的实测口径）：
     * <ul>
     *     <li>不缩放时 256 RPM 的轴 ≈ 4.3 圈/秒 → 在 1~2 像素/格的微缩尺度上严重频闪；</li>
     *     <li>不缩放时 2 RPM 的转盘 30 秒才转一圈 → 看起来就是静止；</li>
     *     <li>整表<b>统一</b>缩放（同一个 k）而不是逐格 clamp：传动比与啮合相位的关系被完整保留，
     *         大齿轮依旧比小齿轮慢一半、方向依旧相反。</li>
     * </ul>
     *
     * <p>快照没有速度表 / 没有正时长 / 最大转速为 0 时返回 0（调用侧据此整体走静态路径）。
     */
    private static float speedScale(PreviewSnapshot snapshot) {
        float seconds = snapshot.animationSeconds();
        float maxAbs = snapshot.maxAbsSpeed();
        if (seconds <= 0.0F || maxAbs <= PreviewSnapshot.SPEED_EPSILON) {
            return 0.0F;
        }
        return (60.0F / seconds) / maxAbs;
    }

    /**
     * 构建每帧动态 pass 的绘制计划（烘焙时算一次，渲染侧每帧零计算、零分配）。
     *
     * <p>相位用 {@code KineticBlockEntityVisual.rotationOffset(state, axis, 微缩坐标)}——
     * 与 Create 自己的公式同源，于是相邻齿轮的齿能互相咬合，而不是随机错位。
     * （Create 还额外加 {@code be.getRotationAngleOffset(axis)}，但那在整个 Create 里只有
     * {@code PoweredShaftBlockEntity} 覆写；v3 快照不含 BE 数据，故此处不加，见
     * {@link PreviewDynamicParts} 的已知局限。）
     */
    private static List<PreviewDynamicCell> buildDynamicCells(PreviewSnapshot snapshot) {
        if (!snapshot.hasSpeeds()) {
            return List.of();
        }
        float scale = speedScale(snapshot);
        if (scale == 0.0F) {
            return List.of();
        }
        List<PreviewDynamicCell> cells = new ArrayList<>();
        int width = snapshot.width();
        int height = snapshot.height();
        for (int i = 0; i < snapshot.movingCount(); i++) {
            int linear = snapshot.movingIndexAt(i);
            BlockState state = snapshot.stateAt(linear);
            if (state == null) {
                continue;
            }
            PreviewDynamicParts.Rotation rotation;
            try {
                rotation = PreviewDynamicParts.resolve(state);
            } catch (Throwable error) {
                continue;
            }
            if (rotation == null || rotation.parts().length == 0) {
                continue;
            }
            int x = linear % width;
            int y = (linear / width) % height;
            int z = linear / (width * height);
            float[] phases = new float[rotation.parts().length];
            for (int p = 0; p < phases.length; p++) {
                try {
                    phases[p] = KineticBlockEntityVisual.rotationOffset(state, rotation.parts()[p].axis(),
                            new BlockPos(x, y, z));
                } catch (Throwable error) {
                    phases[p] = 0.0F;
                }
            }
            cells.add(new PreviewDynamicCell(x, y, z, state, snapshot.movingSpeedAt(i) * scale,
                    rotation, phases, !rotation.replacesStatic()));
        }
        return cells;
    }
}
