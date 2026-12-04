package com.yansunsky.createcmpor.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.yansunsky.createcmpor.CreateCMPOR;
import com.yansunsky.createcmpor.block.FactoryBlockEntity;
import com.yansunsky.createcmpor.block.IOExtensionBlockEntity;
import com.yansunsky.createcmpor.block.StressInputBlockEntity;
import com.yansunsky.createcmpor.block.StressOutputBlockEntity;
import com.yansunsky.createcmpor.init.ModBlockEntities;
import com.yansunsky.createcmpor.init.ModItems;
import com.yansunsky.createcmpor.client.preview.PreviewBakeCache;
import com.yansunsky.createcmpor.preview.PreviewDetail;
import com.simibubi.create.content.kinetics.base.ShaftRenderer;
import com.simibubi.create.content.kinetics.base.SingleAxisRotatingVisual;
import dev.engine_room.flywheel.lib.visualization.SimpleBlockEntityVisualizer;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.network.chat.Component;
import net.minecraft.client.resources.model.ModelResourceLocation;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.EntityRenderersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import org.lwjgl.glfw.GLFW;
import net.neoforged.neoforge.client.event.ModelEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.extensions.common.RegisterClientExtensionsEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;

import java.util.Map;

/**
 * 客户端渲染绑定。
 *
 * <p>三个方块都复用 Create 的传动杆(shaft)旋转渲染：
 * <ul>
 *     <li><b>Flywheel visual</b>（{@link SingleAxisRotatingVisual#shaft}）——当 Flywheel 引擎可用时
 *         由它渲染随转速旋转的传动杆。这是主路径（运行时通常有 Flywheel）。</li>
 *     <li><b>{@link ShaftRenderer}（原版 BER）</b>——仅在无 Flywheel 时兜底渲染传动杆；
 *         应力输出的 {@link StressOutputRenderer} 在两种路径下都会继续绘制双表针。</li>
 * </ul>
 *
 * <p>注意：应力输出方块虽然不提供转速（被动观察者），但它的网络中可能有其他应力源驱动它旋转，
 * 因此也需要注册渲染。{@link com.simibubi.create.content.kinetics.base.KineticBlockEntityRenderer#renderSafe}
 * 在 Flywheel 可用时会直接 return，因此**必须同时注册 Flywheel visual**，否则传动杆永远不渲染。
 *
 * <p>另有三项「手持/物品栏微缩预览」（0.4.2）的注册：{@code ModifyBakingResult} 换物品模型、
 * {@code RegisterClientExtensionsEvent} 挂 BEWLR、{@code RegisterClientReloadListenersEvent} 清缓存。
 * 三者与上面的 {@code RegisterRenderers} 都在 {@code ClientHooks.initClientHooks} 的同一段里 post，
 * 时机一致（顺序：客户端扩展 → 重载监听 → 渲染器 → 模型烘焙）。
 */
@Mod(value = CreateCMPOR.MOD_ID, dist = Dist.CLIENT)
@EventBusSubscriber(modid = CreateCMPOR.MOD_ID, value = Dist.CLIENT)
public class ClientSetup {
    private static KeyMapping togglePreview;
    enum PreviewMode {
        ADAPTIVE(null), BLUR(PreviewDetail.BLUR), LOW(PreviewDetail.LOW), MEDIUM(PreviewDetail.MEDIUM),
        HIGH(PreviewDetail.HIGH), FULL(PreviewDetail.FULL), OFF(null);

        private static final PreviewMode[] CYCLE = values();
        final PreviewDetail detail;

        PreviewMode(PreviewDetail detail) {
            this.detail = detail;
        }

        PreviewMode next() {
            return CYCLE[(ordinal() + 1) % CYCLE.length];
        }

        PreviewDetail itemDetail() {
            return this == HIGH || this == FULL ? detail : PreviewDetail.LOW;
        }
    }

    private static PreviewMode previewMode = PreviewMode.ADAPTIVE;

    @SubscribeEvent
    public static void registerKeyMappings(RegisterKeyMappingsEvent event) {
        togglePreview = new KeyMapping("key.createcmpor.toggle_preview", KeyConflictContext.IN_GAME,
                InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_INSERT, "key.categories.createcmpor");
        event.register(togglePreview);
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        if (togglePreview == null) return;
        Minecraft client = Minecraft.getInstance();
        PreviewMode selected = previewMode;
        while (togglePreview.consumeClick()) {
            if (client.player != null && client.screen == null) selected = selected.next();
        }
        if (selected == previewMode) return;
        previewMode = selected;
        FactoryPreviewRenderer.stopFocusing();
        PreviewBakeCache.cancelItemBake();
        client.player.displayClientMessage(Component.translatable("message.createcmpor.preview_mode."
                + previewMode.name().toLowerCase(java.util.Locale.ROOT)), true);
    }

    static boolean previewsHidden() {
        return previewMode == PreviewMode.OFF;
    }

    static PreviewMode previewMode() {
        return previewMode;
    }

    public ClientSetup(ModContainer container) {
        StressOutputPartials.init();
        container.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);
    }

    @SubscribeEvent
    public static void registerRenderers(EntityRenderersEvent.RegisterRenderers event) {
        event.registerBlockEntityRenderer(ModBlockEntities.IO_EXTENSION.get(), ShaftRenderer::new);
        event.registerBlockEntityRenderer(ModBlockEntities.STRESS_INPUT.get(), ShaftRenderer::new);
        event.registerBlockEntityRenderer(ModBlockEntities.STRESS_OUTPUT.get(), StressOutputRenderer::new);
        event.registerBlockEntityRenderer(ModBlockEntities.FACTORY.get(), FactoryRenderer::new);
        CreateCMPOR.LOGGER.debug("[CreateCMPOR] 已注册 ShaftRenderer BER 兜底");
    }

    @SubscribeEvent
    public static void onClientSetup(FMLClientSetupEvent event) {
        event.enqueueWork(ClientSetup::registerFlywheelVisuals);
        // Ponder（Create 游戏内教程）：注册 CreateCMPOR 的场景插件
        event.enqueueWork(() -> net.createmod.ponder.foundation.PonderIndex.addPlugin(
                new com.yansunsky.createcmpor.ponder.CreateCMPORPonderPlugin()));
    }

    /**
     * 手持/物品栏预览（0.4.2）：把工厂物品的 baked 模型换成
     * {@link FactoryPreviewItemModel}，让 {@code ItemRenderer} 改走
     * {@code IClientItemExtensions#getCustomRenderer().renderByItem(...)}。
     *
     * <p>键必须是 {@code <物品id>#inventory}（{@link ModelResourceLocation#inventory}），这是 Create 的
     * {@code ModelSwapper} 在生产中用的同一条路径。找不到条目只记 debug 并保持原样（模型没烘出来时
     * 不该让客户端崩）。
     */
    @SubscribeEvent
    public static void modifyBakingResult(ModelEvent.ModifyBakingResult event) {
        Map<ModelResourceLocation, BakedModel> models = event.getModels();
        ModelResourceLocation location = ModelResourceLocation.inventory(
                ResourceLocation.fromNamespaceAndPath(CreateCMPOR.MOD_ID, "factory_block"));
        BakedModel original = models.get(location);
        if (original == null) {
            CreateCMPOR.LOGGER.debug("[预览] 未找到 {} ，物品侧微缩预览未启用", location);
            return;
        }
        if (original instanceof FactoryPreviewItemModel) {
            CreateCMPOR.LOGGER.debug("[预览] {} 已经是包装模型，跳过重复换模", location);
            return; // 幂等护栏：重复包装会让机壳自画的拆包装多一层
        }
        models.put(location, new FactoryPreviewItemModel(original));
        CreateCMPOR.LOGGER.debug("[预览] 已接管 {} 的物品渲染（BEWLR）", location);
    }

    /**
     * 注册物品的自定义渲染器。只注册我们自己的物品：NeoForge 的
     * {@code ClientExtensionsManager} 对同一物品重复注册会抛 {@code IllegalStateException}（启动期崩）。
     *
     * <p>时机由现有代码背书：{@code ClientHooks.initClientHooks} 里
     * {@code ClientExtensionsManager.init()} 与 {@code EntityRenderersEvent.RegisterRenderers} 是
     * 同一个方法里先后 post 的。
     */
    @SubscribeEvent
    public static void registerItemClientExtensions(RegisterClientExtensionsEvent event) {
        event.registerItem(FactoryItemClientExtensions.INSTANCE, ModItems.FACTORY.get());
    }

    /**
     * 资源重载（F3+T / 切资源包）后必须清空预览缓存：缓存里握着上一次烘焙产生的顶点缓冲，
     * 而模型/图集已整体换代。
     */
    @SubscribeEvent
    public static void registerReloadListeners(RegisterClientReloadListenersEvent event) {
        ResourceManagerReloadListener listener = manager -> {
            FactoryPreviewRenderer.clear();
            PreviewBakeCache.clear();
        };
        event.registerReloadListener(listener);
    }

    /**
     * 客户端诊断命令（0.4.21）：{@code /ccmporc preview sync} 打印按需同步的缓存与通道状态。
     *
     * <p>客户端没有服务端那个 {@code /ccmpor} 命令树（注册在服务端 dispatcher 上），
     * 所以单独注册一个 {@code /ccmporc}，避免与服务端命令冲突。
     */
    @SubscribeEvent
    public static void registerClientCommands(net.neoforged.neoforge.client.event.RegisterClientCommandsEvent event) {
        event.getDispatcher().register(
                net.minecraft.commands.Commands.literal("ccmporc")
                        .then(net.minecraft.commands.Commands.literal("preview")
                                .then(net.minecraft.commands.Commands.literal("sync")
                                        .executes(context -> {
                                            context.getSource().sendSuccess(() -> net.minecraft.network.chat.Component
                                                    .literal("[预览同步] "
                                                            + com.yansunsky.createcmpor.client.preview.ClientPreviewSync
                                                            .describe()), false);
                                            return 1;
                                        }))));
    }

    private static void registerFlywheelVisuals() {
        SimpleBlockEntityVisualizer.<IOExtensionBlockEntity>builder(ModBlockEntities.IO_EXTENSION.get())
                .factory(SingleAxisRotatingVisual::shaft)
                .skipVanillaRender(be -> false)
                .apply();

        // 应力输入方块**只从 FACING 面接轴** ⇒ 必须用半轴；用全长的 shaft() 会从背面捅出一截。
        SimpleBlockEntityVisualizer.<StressInputBlockEntity>builder(ModBlockEntities.STRESS_INPUT.get())
                .factory(SingleSidedShaftVisual.of())
                .skipVanillaRender(be -> false)
                .apply();

        SimpleBlockEntityVisualizer.<StressOutputBlockEntity>builder(ModBlockEntities.STRESS_OUTPUT.get())
                .factory(SingleAxisRotatingVisual::shaft)
                .skipVanillaRender(be -> false)
                .apply();

        SimpleBlockEntityVisualizer.<FactoryBlockEntity>builder(ModBlockEntities.FACTORY.get())
                .factory(FactoryVisual::factory)
                .skipVanillaRender(be -> false)
                .apply();
    }
}
