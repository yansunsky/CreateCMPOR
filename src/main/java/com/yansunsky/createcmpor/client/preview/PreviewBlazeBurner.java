package com.yansunsky.createcmpor.client.preview;

import com.mojang.blaze3d.vertex.PoseStack;
import com.simibubi.create.content.fluids.tank.FluidTankBlock;
import com.simibubi.create.content.processing.basin.BasinBlock;
import com.simibubi.create.content.processing.burner.BlazeBurnerBlock;
import com.simibubi.create.content.processing.burner.BlazeBurnerBlock.HeatLevel;
import com.simibubi.create.content.processing.burner.BlazeBurnerRenderer;
import net.createmod.catnip.math.AngleHelper;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/** The cage is baked separately. Create draws the blaze from the saved block state. */
record PreviewBlazeBurner(BlockPos pos, BlockState state, HeatLevel heat, float lift, float headAngle) {
    static PreviewBlazeBurner capture(Level world, BlockPos pos, BlockState state) {
        HeatLevel heat = BlazeBurnerBlock.getHeatLevelOf(state);
        if (heat == HeatLevel.NONE) return null;

        BlockPos above = pos.above();
        boolean heating = heat.isAtLeast(HeatLevel.FADING)
                && (BasinBlock.isBasin(world, above) || world.getBlockState(above).getBlock() instanceof FluidTankBlock);
        // Match the settled head pose of Create's burner without ticking a proxy block entity.
        float lift = heating ? 0.175F : 0.0F;
        float headAngle = AngleHelper.rad((AngleHelper.horizontalAngle(state.getValue(BlazeBurnerBlock.FACING)) + 180) % 360);
        return new PreviewBlazeBurner(pos.immutable(), state, heat, lift, headAngle);
    }

    void render(PoseStack pose, MultiBufferSource buffers, Level level) {
        PoseStack.Pose previous = pose.last();
        pose.pushPose();
        try {
            pose.translate(pos.getX(), pos.getY(), pos.getZ());
            BlazeBurnerRenderer.renderShared(pose, null, buffers, level, state, heat, lift, headAngle,
                    heat.isAtLeast(HeatLevel.FADING), false, null, pos.hashCode());
        } finally {
            // Create may leave its own pushed pose on the stack if rendering fails.
            while (pose.last() != previous) {
                pose.popPose();
            }
        }
    }
}
