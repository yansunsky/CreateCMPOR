package com.yansunsky.createcmpor.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.simibubi.create.content.kinetics.base.ShaftRenderer;
import com.yansunsky.createcmpor.block.StressOutputBlock;
import com.yansunsky.createcmpor.block.StressOutputBlockEntity;
import dev.engine_room.flywheel.lib.model.baked.PartialModel;
import net.createmod.catnip.render.CachedBuffers;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.world.level.block.state.BlockState;

/** Flywheel owns the shaft when available; the BER always draws both dial needles. */
public class StressOutputRenderer extends ShaftRenderer<StressOutputBlockEntity> {
    public StressOutputRenderer(BlockEntityRendererProvider.Context context) {
        super(context);
    }

    @Override
    protected void renderSafe(StressOutputBlockEntity be, float partialTicks, PoseStack ms,
                              MultiBufferSource buffer, int light, int overlay) {
        super.renderSafe(be, partialTicks, ms, buffer, light, overlay);
        BlockState state = be.getBlockState();
        ms.pushPose();
        ms.translate(0.5, 0.5, 0.5);
        // Minecraft blockstate Y rotations have the opposite sign to Axis.YP.
        ms.mulPose(Axis.YP.rotationDegrees(-StressOutputBlock.getModelYRotation(
                state.getValue(StressOutputBlock.FACING))));
        ms.translate(-0.5, -0.5, -0.5);
        renderNeedle(ms, buffer, light, state, StressOutputPartials.STRESS_NEEDLE,
                6 / 16f, 9 / 16f, be.getStressDialState(partialTicks));
        renderNeedle(ms, buffer, light, state, StressOutputPartials.SPEED_NEEDLE,
                12 / 16f, 7.5f / 16f, be.getSpeedDialState(partialTicks));
        ms.popPose();
    }

    private static void renderNeedle(PoseStack ms, MultiBufferSource buffer, int light, BlockState state,
                                     PartialModel model, float pivotX, float pivotY, float reading) {
        ms.pushPose();
        // Partials already occupy their absolute panel coordinates; rotate around their own pivots.
        ms.translate(pivotX, pivotY, 14.65f / 16f);
        ms.mulPose(Axis.ZP.rotationDegrees(135 - 180 * reading));
        ms.translate(-pivotX, -pivotY, -14.65f / 16f);
        CachedBuffers.partial(model, state).light(light).renderInto(ms, buffer.getBuffer(RenderType.solid()));
        ms.popPose();
    }
}
