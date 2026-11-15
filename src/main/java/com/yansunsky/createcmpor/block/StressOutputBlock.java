package com.yansunsky.createcmpor.block;

import com.yansunsky.createcmpor.init.ModBlockEntities;
import com.simibubi.create.content.kinetics.base.DirectionalKineticBlock;
import com.simibubi.create.foundation.block.IBE;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * 应力输出方块（放置于压缩空间内部）。
 *
 * <p>双表盘同时显示网络负载与实际转速。继承 {@link DirectionalKineticBlock}，
 * 沿 {@code FACING} 轴的两端接入 Create 应力网络。
 *
 * <p>与应力输入方块不同，本方块<b>不作为应力源</b>，而是被动观察者：
 * 它接入现有应力网络，但不提供任何虚拟容量或转速。
 * 评估期每秒采样网络的 capacity 和 stress（virtualCapacity=0），
 * 采样类型标记为 {@link com.yansunsky.createcmpor.stress.StressEvaluationRegistry.SampleType#OUTPUT}，
 * 评估结束后聚合计算工厂的 output 可提供应力。
 *
 * <p>含 {@code ACTIVE} 状态，默认 {@code false}（不激活），后续由本模组平行房间评估流程自动激活。
 */
public class StressOutputBlock extends DirectionalKineticBlock implements IBE<StressOutputBlockEntity> {

    public static final BooleanProperty ACTIVE = BlockStateProperties.POWERED;

    private static final VoxelShape[] SHAPES = createShapes();

    private static VoxelShape[] createShapes() {
        VoxelShape body = Shapes.or(box(2, 2, 1, 14, 14, 13), box(1, 2, 13, 15, 14, 15));
        VoxelShape vertical = Shapes.or(body, box(5, 1, 5, 11, 15, 11), box(6, 0, 6, 10, 16, 10));
        VoxelShape horizontal = Shapes.or(body, box(1, 5, 5, 15, 11, 11), box(0, 6, 6, 16, 10, 10));
        VoxelShape[] shapes = new VoxelShape[Direction.values().length];
        for (Direction facing : Direction.values()) {
            VoxelShape shape = facing.getAxis() == Direction.Axis.Y ? vertical : horizontal;
            for (int turn = 0; turn < getModelYRotation(facing) / 90; turn++) {
                VoxelShape[] rotated = {Shapes.empty()};
                // Blockstate Y+ is a negative right-handed rotation: SOUTH turns WEST.
                shape.forAllBoxes((minX, minY, minZ, maxX, maxY, maxZ) ->
                        rotated[0] = Shapes.or(rotated[0], Shapes.box(
                                1 - maxZ, minY, minX, 1 - minZ, maxY, maxX)));
                shape = rotated[0];
            }
            shapes[facing.ordinal()] = shape;
        }
        return shapes;
    }

    /** Shared by the collision shape and the client needles; both panels stay upright. */
    public static int getModelYRotation(Direction facing) {
        return switch (facing) {
            case DOWN, EAST -> 0;
            case UP, WEST -> 180;
            case NORTH -> 270;
            case SOUTH -> 90;
        };
    }

    public StressOutputBlock(Properties properties) {
        super(properties);
        registerDefaultState(defaultBlockState().setValue(ACTIVE, false));
    }

    @Override
    public VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        return SHAPES[state.getValue(FACING).ordinal()];
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        super.createBlockStateDefinition(builder);
        builder.add(ACTIVE);
    }

    /** 双面接入：FACING 及其对称面都能接传动轴并传递应力（对穿轴，像应力表）。 */
    @Override
    public boolean hasShaftTowards(LevelReader world, BlockPos pos, BlockState state, Direction face) {
        Direction facing = state.getValue(FACING);
        return face == facing || face == facing.getOpposite();
    }

    @Override
    public Direction.Axis getRotationAxis(BlockState state) {
        return state.getValue(FACING).getAxis();
    }

    @Override
    protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player,
                                               BlockHitResult hit) {
        if (!level.isClientSide()) {
            if (!com.yansunsky.createcmpor.Config.DEV_MANUAL_ACTIVATION.get()) {
                // 生产模式：右键激活为 debug 功能，静默不提示
                return InteractionResult.PASS;
            }
            boolean newActive = !state.getValue(ACTIVE);
            level.setBlock(pos, state.setValue(ACTIVE, newActive), Block.UPDATE_ALL);
            if (level.getBlockEntity(pos) instanceof StressOutputBlockEntity be) {
                be.onActiveChanged();
            }
            com.yansunsky.createcmpor.CreateCMPOR.LOGGER.debug("[CreateCMPOR] stress_output @{} 手动切换 -> {}", pos, newActive);
            player.displayClientMessage(
                    net.minecraft.network.chat.Component.translatable(
                            newActive ? "message.createcmpor.stress_output.activated"
                                    : "message.createcmpor.stress_output.deactivated"),
                    true);
        }
        return InteractionResult.sidedSuccess(level.isClientSide());
    }

    @Override
    public Class<StressOutputBlockEntity> getBlockEntityClass() {
        return StressOutputBlockEntity.class;
    }

    @Override
    public BlockEntityType<? extends StressOutputBlockEntity> getBlockEntityType() {
        return ModBlockEntities.STRESS_OUTPUT.get();
    }
}
