package com.yansunsky.createcmpor.evaluation;

import com.simibubi.create.content.processing.burner.BlazeBurnerBlock;
import com.simibubi.create.content.processing.burner.BlazeBurnerBlock.HeatLevel;
import com.simibubi.create.content.processing.burner.BlazeBurnerBlockEntity;
import com.simibubi.create.content.processing.burner.BlazeBurnerBlockEntity.FuelType;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

final class EvaluationBurnerHeat {
    private EvaluationBurnerHeat() {
    }

    static void clear(ServerLevel level, LevelChunk chunk, AABB bounds) {
        for (BlockPos pos : chunk.getBlockEntitiesPos()) {
            if (bounds.contains(Vec3.atCenterOf(pos))
                    && chunk.getBlockState(pos).getBlock() instanceof BlazeBurnerBlock
                    && chunk.getBlockEntity(pos) instanceof BlazeBurnerBlockEntity burner) {
                clear(level, burner);
            }
        }
    }

    private static void clear(ServerLevel level, BlazeBurnerBlockEntity burner) {
        HeatLevel heat = burner.getHeatLevelFromBlock();
        if (!burner.isCreative() && burner.getActiveFuel() == FuelType.NONE && burner.getRemainingBurnTime() == 0
                && (heat == HeatLevel.NONE || heat == HeatLevel.SMOULDERING)) {
            return;
        }
        CompoundTag data = burner.saveWithoutMetadata(level.registryAccess());
        data.remove("isCreative");
        data.remove("burnTimeRemaining");
        data.putInt("fuelLevel", FuelType.NONE.ordinal());
        burner.loadWithComponents(data, level.registryAccess());
        if (heat != HeatLevel.NONE) {
            burner.updateBlockState();
        }
        burner.setChanged();
    }
}
