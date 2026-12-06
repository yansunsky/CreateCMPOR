package com.yansunsky.createcmpor.client.preview;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.AllPartialModels;
import com.simibubi.create.content.kinetics.base.KineticBlockEntityVisual;
import com.simibubi.create.content.kinetics.steamEngine.SteamEngineBlock;
import com.yansunsky.createcmpor.preview.PreviewSnapshot;
import dev.engine_room.flywheel.lib.model.baked.PartialModel;
import net.createmod.catnip.math.AngleHelper;
import net.createmod.catnip.render.CachedBuffers;
import net.createmod.catnip.render.SuperByteBuffer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Direction.Axis;
import net.minecraft.core.Direction.AxisDirection;
import net.minecraft.util.Mth;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.jetbrains.annotations.Nullable;

record PreviewSteamEngine(BlockPos pos, BlockState state, Direction facing, boolean flipped,
                          boolean reverseAngle, float rpm, float phaseDegrees) {
    @Nullable
    static PreviewSteamEngine capture(BlockGetter world, PreviewSnapshot snapshot, BlockPos pos,
                                      BlockState state, float speedScale) {
        BlockPos shaftPos = SteamEngineBlock.getShaftPos(state, pos);
        BlockState shaft = world.getBlockState(shaftPos);
        if (!AllBlocks.POWERED_SHAFT.has(shaft) || !SteamEngineBlock.isShaftValid(state, shaft)) {
            return null;
        }
        Direction facing = SteamEngineBlock.getFacing(state);
        Axis engineAxis = facing.getAxis();
        Axis shaftAxis = shaft.getValue(BlockStateProperties.AXIS);
        boolean flipped = engineAxis.isHorizontal() ? shaftAxis == Axis.Y : shaftAxis == Axis.Z;
        boolean reverse = shaftAxis.isHorizontal() && ((engineAxis == Axis.X)
                ^ (facing.getAxisDirection() == AxisDirection.POSITIVE));
        reverse ^= shaftAxis == Axis.X && facing == Direction.DOWN;
        int shaftIndex = shaftPos.getX() + snapshot.width() * (shaftPos.getY() + snapshot.height() * shaftPos.getZ());
        float rpm = snapshot.speedAt(shaftIndex) * speedScale;
        float phase = KineticBlockEntityVisual.rotationOffset(shaft, shaftAxis, shaftPos);
        return new PreviewSteamEngine(pos.immutable(), state, facing, flipped, reverse, rpm, phase);
    }

    void render(PoseStack pose, VertexConsumer vertices, int light, float time) {
        float angle = ((time * rpm * 0.3F + phaseDegrees) % 360.0F) * Mth.DEG_TO_RAD;
        if (reverseAngle) {
            angle = -angle;
        }
        // Create 的曲柄半径、连杆长度和局部枢轴，单位为方块。
        float crank = 0.375F;
        float rod = 0.875F;
        float sin = Mth.sin(angle);
        float cos = Mth.cos(angle);
        float pistonOffset = crank * sin - Mth.sqrt(Mth.square(rod) - Mth.square(crank * cos));
        float rodReach = Mth.sqrt(Mth.square(pistonOffset - crank * sin));
        float rodAngle = (float) Math.acos(rodReach / rod) * (cos >= 0.0F ? 1.0F : -1.0F);
        float pistonPosition = pistonOffset + 1.25F;

        pose.pushPose();
        try {
            pose.translate(pos.getX(), pos.getY(), pos.getZ());
            SuperByteBuffer piston = oriented(AllPartialModels.ENGINE_PISTON);
            piston.translate(0.0F, pistonPosition, 0.0F);
            piston.light(light).renderInto(pose, vertices);

            SuperByteBuffer linkage = oriented(AllPartialModels.ENGINE_LINKAGE);
            linkage.translate(0.0F, 1.0F + pistonPosition, 0.0F);
            linkage.translate(0.0F, 0.25F, 0.5F);
            linkage.rotateX(rodAngle);
            linkage.translate(0.0F, -0.25F, -0.5F);
            linkage.light(light).renderInto(pose, vertices);

            SuperByteBuffer connector = oriented(AllPartialModels.ENGINE_CONNECTOR);
            connector.translate(0.0F, 2.0F, 0.0F);
            connector.center();
            connector.rotateX(-(angle + Mth.HALF_PI));
            connector.uncenter();
            connector.light(light).renderInto(pose, vertices);
        } finally {
            pose.popPose();
        }
    }

    private SuperByteBuffer oriented(PartialModel model) {
        SuperByteBuffer buffer = CachedBuffers.partial(model, state);
        buffer.center();
        buffer.rotateYDegrees(AngleHelper.horizontalAngle(facing));
        buffer.rotateXDegrees(AngleHelper.verticalAngle(facing) + 90.0F);
        if (flipped) {
            buffer.rotateYDegrees(-90.0F);
        }
        buffer.uncenter();
        return buffer;
    }
}
