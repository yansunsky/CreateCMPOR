package com.yansunsky.createcmpor.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.compactmods.machines.api.CompactMachines;
import dev.compactmods.machines.api.room.history.RoomExitResult;
import dev.compactmods.machines.shrinking.PersonalShrinkingDevice;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.CompletableFuture;

/** 通过个人缩小装置离开时，更新 Compact Machines 自带的个人出生点。 */
@Mixin(PersonalShrinkingDevice.class)
public abstract class PersonalShrinkingDeviceMixin {

    @WrapOperation(method = "use", at = @At(value = "INVOKE", remap = false, target =
            "Ldev/compactmods/machines/room/RoomHelper;teleportPlayerOutOfRoom(Lnet/minecraft/server/level/ServerPlayer;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<RoomExitResult> createcmpor$rememberRoomExit(
            ServerPlayer player, Operation<CompletableFuture<RoomExitResult>> teleport) {
        var sourceLevel = player.serverLevel();
        var exitPosition = player.position();
        var room = CompactMachines.chunkManager().findRoomByChunk(player.chunkPosition())
                .flatMap(code -> CompactMachines.room(player.server, code))
                .orElse(null);
        if (room == null || room.level() != sourceLevel || !room.boundaries().innerBounds().contains(exitPosition)) {
            return teleport.call(player);
        }

        var exitRotation = player.getRotationVector();
        var sourceBounds = room.boundaries().outerBounds();
        return teleport.call(player).thenApply(result -> {
            // CM can report success even when a dimension travel event canceled the move.
            if (result.successful() && (player.serverLevel() != sourceLevel || !sourceBounds.contains(player.position()))) {
                CompactMachines.spawnManagers().get(room.code())
                        .setPlayerSpawn(player.getUUID(), exitPosition, exitRotation);
            }
            return result;
        });
    }
}
