package com.yansunsky.createcmpor.compat.cm;

import com.mojang.authlib.GameProfile;
import dev.compactmods.machines.api.CompactMachines;
import dev.compactmods.machines.api.dimension.MissingDimensionException;
import dev.compactmods.machines.api.room.RoomInstance;
import dev.compactmods.machines.api.room.template.RoomTemplate;
import dev.compactmods.machines.machine.block.BoundCompactMachineBlockEntity;
import dev.compactmods.machines.room.spawn.RoomSpawnManagers;
import dev.compactmods.machines.shrinking.Shrinking;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityTravelToDimensionEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.UUID;
import java.util.function.Consumer;

@GameTestHolder("createcmpor")
@PrefixGameTestTemplate(false)
public final class CompactMachinesRoomReturnGameTests {

    @GameTest(template = "io_fixture", batch = "compact_machines_room_return")
    public static void shrinking_device_remembers_last_successful_room_exit(GameTestHelper helper) throws MissingDimensionException {
        var level = helper.getLevel();
        var player = testPlayer(level, "cmpor_return");
        var visitor = testPlayer(level, "cmpor_visitor");
        try {
            var firstMachine = helper.absolutePos(new BlockPos(1, 2, 1));
            var secondMachine = helper.absolutePos(new BlockPos(3, 2, 1));
            var room = bindRoom(helper, player, firstMachine);
            var otherRoom = bindRoom(helper, player, secondMachine);
            var spawns = CompactMachines.spawnManagers().get(room.code());
            var defaultPosition = spawns.spawns().defaultSpawn().position();
            enter(helper, player, firstMachine, room, defaultPosition);

            var inner = room.boundaries().innerBounds();
            var exit = new Vec3(inner.minX + 2.25, inner.minY + 1, inner.minZ + 2.75);
            player.moveTo(exit.x, exit.y, exit.z, 63, -12);
            room.level().setBlockAndUpdate(BlockPos.containing(defaultPosition), Blocks.STONE.defaultBlockState());
            leave(player);
            helper.assertTrue(player.serverLevel() == level, "device leaves the Compact Machines dimension");
            var saved = spawns.spawns().forPlayer(player.getUUID());
            helper.assertTrue(saved.isPresent(), "successful exit records the player's position");
            helper.assertValueEqual(saved.orElseThrow().position(), exit, "saved coordinates retain fractional blocks");

            helper.assertTrue(spawns.spawns().forPlayer(visitor.getUUID()).isEmpty(), "visitor has no spawn in first room");
            enter(helper, visitor, firstMachine, room, defaultPosition);
            var otherSpawns = CompactMachines.spawnManagers().get(otherRoom.code());
            helper.assertTrue(otherSpawns.spawns().forPlayer(player.getUUID()).isEmpty(), "player has no spawn in the second room");
            enter(helper, player, secondMachine, otherRoom, otherSpawns.spawns().defaultSpawn().position());
            leave(player);
            helper.assertTrue(player.serverLevel() == level, "player can leave the second room normally");

            enter(helper, player, firstMachine, room, exit);
            helper.assertTrue(player.getXRot() == -12 && player.getYRot() == 63, "saved view direction is restored");

            player.moveTo(exit.x + 1, exit.y, exit.z, 0, 0);
            Consumer<EntityTravelToDimensionEvent> cancel = event -> {
                if (event.getEntity() == player) {
                    event.setCanceled(true);
                }
            };
            NeoForge.EVENT_BUS.addListener(cancel);
            try {
                leave(player);
                helper.assertTrue(player.serverLevel() == room.level(), "canceled travel leaves the player inside");
                helper.assertValueEqual(spawns.spawns().forPlayer(player.getUUID()).orElseThrow().position(), exit,
                        "canceled travel preserves the previously saved position");
            } finally {
                NeoForge.EVENT_BUS.unregister(cancel);
            }
            CompactMachines.spawnManagers().save();
            var loaded = new RoomSpawnManagers(level.getServer()).get(room.code()).spawns();
            helper.assertValueEqual(loaded.forPlayer(player.getUUID()).orElseThrow().position(), exit,
                    "saved coordinates survive a fresh spawn manager loading the room file");
            helper.succeed();
        } finally {
            removeTestPlayer(visitor);
            removeTestPlayer(player);
        }
    }

    private static ServerPlayer testPlayer(ServerLevel level, String name) {
        var server = level.getServer();
        var profile = new GameProfile(UUID.randomUUID(), name);
        var player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
        var connection = new Connection(PacketFlow.SERVERBOUND);
        new EmbeddedChannel(connection);
        player.connection = new ServerGamePacketListenerImpl(server, connection, player,
                CommonListenerCookie.createInitial(profile, false)) {
            @Override
            public void send(Packet<?> packet, PacketSendListener listener) {
                // Headless player with real server-side dimension transitions.
            }
        };
        level.addNewPlayer(player);
        return player;
    }

    private static void removeTestPlayer(ServerPlayer player) {
        player.serverLevel().removePlayerImmediately(player, Entity.RemovalReason.DISCARDED);
        ((EmbeddedChannel) player.connection.getConnection().channel()).finishAndReleaseAll();
    }

    private static RoomInstance bindRoom(GameTestHelper helper, ServerPlayer player, BlockPos machinePos)
            throws MissingDimensionException {
        var template = RoomTemplate.builder().withInternalSize(7, 5, 7)
                .withFloor(Blocks.STONE.defaultBlockState()).build();
        var room = CompactMachines.newRoom(player.server, template, player.getUUID());
        var block = BuiltInRegistries.BLOCK.get(ResourceLocation.fromNamespaceAndPath("compactmachines", "machine"));
        var level = helper.getLevel();
        level.setBlockAndUpdate(machinePos, block.defaultBlockState());
        var machine = (BoundCompactMachineBlockEntity) level.getBlockEntity(machinePos);
        machine.setOwner(player.getUUID());
        machine.setConnectedRoom(room.code());
        return room;
    }

    private static void enter(GameTestHelper helper, ServerPlayer player, BlockPos machine, RoomInstance room, Vec3 expected) {
        var level = helper.getLevel();
        player.moveTo(machine.getX() + 0.5, machine.getY() + 1.0, machine.getZ() + 0.5, 0, 0);
        var device = new ItemStack(Shrinking.PERSONAL_SHRINKING_DEVICE.get());
        var hit = new BlockHitResult(Vec3.atCenterOf(machine), Direction.UP, machine, false);
        var result = level.getBlockState(machine).useItemOn(device, level, player, InteractionHand.MAIN_HAND, hit);
        helper.assertValueEqual(result, ItemInteractionResult.SUCCESS, "bound machine accepts the shrinking device");
        helper.assertTrue(player.serverLevel() == room.level(), "machine use enters Compact Machines");
        helper.assertValueEqual(player.position(), expected, "actual room arrival coordinates");
    }

    private static void leave(ServerPlayer player) {
        var device = Shrinking.PERSONAL_SHRINKING_DEVICE.get();
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(device));
        device.use(player.serverLevel(), player, InteractionHand.MAIN_HAND);
    }
}
