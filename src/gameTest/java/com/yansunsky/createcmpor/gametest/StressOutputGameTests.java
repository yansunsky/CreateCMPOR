package com.yansunsky.createcmpor.gametest;

import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.kinetics.KineticNetwork;
import com.simibubi.create.content.kinetics.base.IRotate.StressImpact;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import com.yansunsky.createcmpor.block.StressOutputBlock;
import com.yansunsky.createcmpor.block.StressOutputBlockEntity;
import com.yansunsky.createcmpor.init.ModBlocks;
import com.yansunsky.createcmpor.stress.StressEvaluationRegistry;
import com.yansunsky.createcmpor.stress.StressEvaluationRegistry.Sample;
import com.yansunsky.createcmpor.stress.StressProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Uses registered blocks, Create's real network/sync/NBT, and the production sampling registry. */
@GameTestHolder("createcmpor")
@PrefixGameTestTemplate(false)
public final class StressOutputGameTests {
    private static final BlockPos OUTPUT = new BlockPos(4, 2, 2);

    private StressOutputGameTests() {
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void passive_output_never_generates_speed_capacity_or_stress(GameTestHelper helper) {
        List<KineticBlockEntity> members = new ArrayList<>();
        for (boolean active : new boolean[]{false, true}) {
            BlockPos relative = new BlockPos(active ? 6 : 2, 2, 2);
            helper.setBlock(relative, outputState(active));
            members.add(helper.getBlockEntity(relative));
            for (Direction end : new Direction[]{Direction.WEST, Direction.EAST}) {
                helper.setBlock(relative.relative(end), AllBlocks.SHAFT.getDefaultState()
                        .setValue(BlockStateProperties.AXIS, Direction.Axis.X));
                members.add(helper.getBlockEntity(relative.relative(end)));
            }
        }
        helper.runAfterDelay(10, () -> {
            for (KineticBlockEntity member : members) {
                assertFloat(helper, member.getGeneratedSpeed(), 0, "An unpowered observer/shaft must not generate RPM");
                assertFloat(helper, member.calculateAddedStressCapacity(), 0, "Observer/shaft capacity must be zero");
                assertFloat(helper, member.calculateStressApplied(), 0, "Observer/shaft impact must be zero");
                assertFloat(helper, member.getSpeed(), 0, "Both active states and adjacent shafts must stay stopped");
                assertFloat(helper, member.getTheoreticalSpeed(), 0, "No theoretical RPM may appear without a source");
            }
            helper.succeed();
        });
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void network_sync_sends_once_for_changes_and_never_duplicates_base_overload_packets(GameTestHelper helper) {
        requireStressEnabled(helper);
        ProbeOutput output = placeProbe(helper, false);
        output.setNetwork(output.getBlockPos().asLong());
        output.setSpeed(-64);
        expectSync(helper, output, 8192, 2048, 3, 1, "Initial non-overloaded totals need a client update");
        expectSync(helper, output, 8192, 2048, 3, 0, "Identical totals must not resend");
        expectSync(helper, output, 8192, 2048, 4, 0, "Only network size changed; instrument data is identical");
        expectSync(helper, output, 8192, 4096, 4, 1, "Ordinary stress change must sync");
        expectSync(helper, output, 16384, 4096, 4, 1, "Ordinary capacity change must sync");
        expectSync(helper, output, 2048, 4096, 4, 1, "Base overload transition already sends exactly once");
        helper.assertTrue(output.isOverStressed(), "Fixture must actually enter Create's overloaded state");
        expectSync(helper, output, 2048, 4096, 4, 0, "Unchanged overload must not resend");
        expectSync(helper, output, 2048, 8192, 4, 1, "A changed overloaded total must still sync once");
        expectSync(helper, output, 8192, 2048, 4, 1, "Base overload recovery must not get a duplicate packet");
        helper.assertTrue(!output.isOverStressed(), "Fixture must actually recover from overload");
        helper.succeed();
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void live_instruments_keep_exact_su_and_actual_rpm_even_when_inactive(GameTestHelper helper) {
        requireStressEnabled(helper);
        StressOutputBlockEntity output = placeOutput(helper, false);
        KineticNetwork network = networkWithTotals(output, 8192, 2048, -64);
        helper.assertTrue(!output.isActive(), "This test must exercise ACTIVE=false");
        helper.assertTrue(network.members.containsKey(output), "Fixture must use a real registered network member");
        assertFloat(helper, network.calculateCapacity(), 8192, "Network totals already contain the RPM multiplier");
        assertFloat(helper, network.calculateStress(), 2048, "Actual network stress is measured in SU");
        assertFloat(helper, output.getNetworkCapacity(), 8192, "Live capacity");
        assertFloat(helper, output.getNetworkStress(), 2048, "Live stress");
        assertFloat(helper, output.getRemainingCapacity(), 6144, "Live remaining capacity");
        assertFloat(helper, output.getStressDialTarget(), .25f, "Load dial must show 25 percent");
        assertFloat(helper, output.getSpeedDialTarget(), .25f, "Speed dial must use abs(actual RPM)/256");
        // Catnip forGoggles() reads Minecraft.getInstance().font; validate tooltip rows on a real client.
        assertFloat(helper, Math.abs(output.getSpeed()), 64, "Live actual RPM");
        helper.assertTrue(!output.isOverStressed(), "Normal network must not be overloaded");
        output.setSpeed(-512);
        assertFloat(helper, output.getSpeedDialTarget(), 1, "Speed dial must clamp above its 256 RPM scale");
        assertFloat(helper, Math.abs(output.getSpeed()), 512, "Actual RPM must retain values above the dial scale");
        output.setSpeed(-64);

        network.initFromTE(2048, 8192, 3);
        network.sync();
        assertFloat(helper, output.getSpeed(), 0, "Create suppresses actual RPM while overloaded");
        assertFloat(helper, output.getTheoreticalSpeed(), -64, "Overload must preserve the incoming theoretical RPM");
        assertFloat(helper, output.getRemainingCapacity(), 0, "Remaining capacity cannot be negative");
        assertFloat(helper, output.getStressDialTarget(), 1, "Overloaded load dial must be full");
        assertFloat(helper, output.getSpeedDialTarget(), 0, "Overloaded speed dial must stop");
        assertFloat(helper, output.getNetworkStress(), 8192, "Overloaded stress must remain exact SU");
        assertFloat(helper, output.getNetworkCapacity(), 2048, "Overloaded capacity must remain exact SU");
        helper.assertTrue(output.isOverStressed(), "Network must retain its overloaded state");

        network.initFromTE(0, 0, 3);
        network.sync();
        output.setSpeed(0);
        helper.assertTrue(output.hasNetwork() && !output.isOverStressed(), "An empty network is connected and not overloaded");
        assertFloat(helper, output.getNetworkCapacity(), 0, "Empty network capacity");
        assertFloat(helper, output.getNetworkStress(), 0, "Empty network stress");
        assertFloat(helper, output.getRemainingCapacity(), 0, "Empty network remaining SU");
        assertFloat(helper, output.getSpeed(), 0, "Stopped actual RPM");
        assertFloat(helper, output.getSpeedDialTarget(), 0, "Stopped speed dial must reset");
        assertFloat(helper, output.getStressDialTarget(), 0, "Empty network load dial must reset");

        output.setNetwork(null);
        output.setSpeed(-64);
        output.updateFromNetwork(8192, 2048, 3); // Stale kinetic cache must not leak after disconnect.
        helper.assertTrue(!output.hasNetwork(), "Fixture must actually be disconnected");
        assertFloat(helper, output.getNetworkCapacity(), 0, "Disconnected instruments must hide stale capacity");
        assertFloat(helper, output.getNetworkStress(), 0, "Disconnected instruments must hide stale stress");
        assertFloat(helper, output.getRemainingCapacity(), 0, "Disconnected instruments must hide stale remaining SU");
        assertFloat(helper, output.getStressDialTarget(), 0, "Disconnected stress dial must reset");
        assertFloat(helper, output.getSpeedDialTarget(), 0, "Disconnected speed dial must reset");
        helper.succeed();
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void sampling_keeps_room_gate_twenty_tick_interval_and_theoretical_rpm(GameTestHelper helper) {
        requireStressEnabled(helper);
        StressOutputBlockEntity output = placeOutput(helper, false);
        KineticNetwork network = networkWithTotals(output, 8192, 2048, -64);
        // A real upstream shaft keeps KineticBlockEntity.validateKinetics from clearing incoming speed.
        helper.setBlock(OUTPUT.west(), AllBlocks.SHAFT.getDefaultState()
                .setValue(BlockStateProperties.AXIS, Direction.Axis.X));
        KineticBlockEntity upstream = helper.getBlockEntity(OUTPUT.west());
        upstream.setNetwork(output.network);
        upstream.setSpeed(-64);
        upstream.updateSpeed = false;
        output.setSource(upstream.getBlockPos());
        output.updateSpeed = false;
        String room = "output-gametest-" + output.getBlockPos().asLong();
        StressEvaluationRegistry.clear(room);
        try {
            output.bindEvaluation(room);
            output.tick();
            helper.assertTrue(samples(room, output.getBlockPos()).isEmpty(), "Inactive output must not sample");
            assertFloat(helper, output.getNetworkCapacity(), 8192, "Inactive output still displays live totals");
            helper.setBlock(OUTPUT, outputState(true));
            output = helper.getBlockEntity(OUTPUT);
            output.bindEvaluation(null);
            output.tick();
            helper.assertTrue(samples(room, output.getBlockPos()).isEmpty(), "Unbound active output must not sample");
            output.bindEvaluation(room);
            output.tick();
            List<Sample> series = samples(room, output.getBlockPos());
            helper.assertTrue(series.size() == 1, "Bound active output must immediately produce the first sample");
            assertSample(helper, series.getFirst(), output, 8192, 2048, 64);
            for (int tick = 0; tick < 19; tick++)
                output.tick();
            helper.assertTrue(samples(room, output.getBlockPos()).size() == 1,
                    "The next 19 ticks must not produce another sample");
            output.tick();
            helper.assertTrue(samples(room, output.getBlockPos()).size() == 2,
                    "The twentieth tick must produce exactly one more sample");
            StressProfile normal = StressEvaluationRegistry.consume(room);
            assertFloat(helper, normal.outputSU(), 6144, "Sampling must not multiply already-scaled SU by RPM again");
            assertFloat(helper, normal.outputRPM(), 64, "Normal sample RPM");
            assertFloat(helper, normal.inputSU(), 0, "Normal network must not create input demand");

            network.initFromTE(2048, 8192, 3);
            network.sync();
            for (int tick = 0; tick < 20; tick++)
                output.tick();
            series = samples(room, output.getBlockPos());
            helper.assertTrue(series.size() == 1, "Overloaded network must continue the original sampling cadence");
            assertSample(helper, series.getFirst(), output, 2048, 8192, 64);
            assertFloat(helper, output.getSpeed(), 0, "Overloaded actual RPM must be zero while sampling");
            assertFloat(helper, output.getSpeedDialTarget(), 0, "Overloaded sampling must leave the speed instrument stopped");
            StressProfile overloaded = StressEvaluationRegistry.consume(room);
            assertFloat(helper, overloaded.inputSU(), 6144, "Overloaded sample must retain exact SU demand");
            assertFloat(helper, overloaded.inputRPM(), 64, "Overloaded sample must retain theoretical RPM");
            assertFloat(helper, overloaded.outputSU(), 0, "Overload cannot create an output surplus");
        } finally {
            StressEvaluationRegistry.clear(room);
        }
        helper.succeed();
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void inherited_client_packet_nbt_roundtrips_network_overload_and_room_binding(GameTestHelper helper) {
        requireStressEnabled(helper);
        ProbeOutput sender = placeProbe(helper, false);
        networkWithTotals(sender, 8192, 2048, -64);
        sender.bindEvaluation("output-packet-room");
        ProbeOutput receiver = new ProbeOutput(sender.getBlockPos(), sender.getBlockState());
        receiver.setLevel(helper.getLevel());
        CompoundTag packet = sender.writePacket(helper.getLevel().registryAccess());
        helper.assertTrue(packet.getString("RoomCode").equals("output-packet-room"), "RoomCode must keep its existing NBT key");
        receiver.readPacket(packet, helper.getLevel().registryAccess());
        helper.assertTrue(receiver.hasNetwork() && receiver.network.equals(sender.network), "Client packet must retain network id");
        assertFloat(helper, receiver.getNetworkCapacity(), 8192, "Client packet capacity");
        assertFloat(helper, receiver.getNetworkStress(), 2048, "Client packet stress");
        assertFloat(helper, receiver.getRemainingCapacity(), 6144, "Client packet remaining SU");
        assertFloat(helper, receiver.getSpeed(), -64, "Client packet actual RPM");
        assertFloat(helper, receiver.getStressDialTarget(), .25f, "Client packet load dial target");
        assertFloat(helper, receiver.getSpeedDialTarget(), .25f, "Client packet speed dial target");

        sender.updateFromNetwork(2048, 8192, 3);
        receiver.readPacket(sender.writePacket(helper.getLevel().registryAccess()), helper.getLevel().registryAccess());
        helper.assertTrue(receiver.isOverStressed(), "Inherited read must restore overload from capacity/stress");
        assertFloat(helper, receiver.getSpeed(), 0, "Overloaded packet actual RPM");
        assertFloat(helper, receiver.getTheoreticalSpeed(), -64, "Overloaded packet theoretical RPM");
        assertFloat(helper, receiver.getStressDialTarget(), 1, "Overloaded packet load dial target");
        assertFloat(helper, receiver.getSpeedDialTarget(), 0, "Overloaded packet speed dial target");
        assertFloat(helper, receiver.getRemainingCapacity(), 0, "Overloaded packet remaining SU");

        sender.bindEvaluation(null);
        sender.setNetwork(null);
        sender.setSpeed(0);
        receiver.readPacket(sender.writePacket(helper.getLevel().registryAccess()), helper.getLevel().registryAccess());
        helper.assertTrue(!receiver.hasNetwork(), "A disconnected packet must clear the old network");
        helper.assertTrue(!receiver.writePacket(helper.getLevel().registryAccess()).contains("RoomCode"),
                "An absent RoomCode must clear the previous binding");
        assertFloat(helper, receiver.getNetworkCapacity(), 0, "Disconnect packet clears capacity");
        assertFloat(helper, receiver.getNetworkStress(), 0, "Disconnect packet clears stress");
        assertFloat(helper, receiver.getSpeed(), 0, "Disconnect packet clears RPM");
        helper.succeed();
    }

    private static BlockState outputState(boolean active) {
        return ModBlocks.STRESS_OUTPUT.get().defaultBlockState()
                .setValue(StressOutputBlock.FACING, Direction.EAST).setValue(StressOutputBlock.ACTIVE, active);
    }

    private static StressOutputBlockEntity placeOutput(GameTestHelper helper, boolean active) {
        helper.setBlock(OUTPUT, outputState(active));
        return helper.getBlockEntity(OUTPUT);
    }

    private static ProbeOutput placeProbe(GameTestHelper helper, boolean active) {
        placeOutput(helper, active);
        ProbeOutput output = new ProbeOutput(helper.absolutePos(OUTPUT), helper.getBlockState(OUTPUT));
        helper.getLevel().setBlockEntity(output);
        return output;
    }

    private static KineticNetwork networkWithTotals(StressOutputBlockEntity output, float capacity, float stress, float rpm) {
        output.setNetwork(output.getBlockPos().asLong());
        output.setSpeed(rpm);
        KineticNetwork network = output.getOrCreateNetwork();
        // Create's actual persisted-network initializer: supplied totals are SU, not per-RPM impact.
        network.initFromTE(capacity, stress, 3);
        network.sync();
        return network;
    }

    private static void requireStressEnabled(GameTestHelper helper) {
        helper.assertTrue(StressImpact.isEnabled(), "Overload fixture requires Create stress enabled");
    }

    private static void expectSync(GameTestHelper helper, ProbeOutput output, float capacity, float stress,
                                   int size, int expected, String message) {
        output.sentData = 0;
        output.updateFromNetwork(capacity, stress, size);
        helper.assertTrue(output.sentData == expected, message + ": packets=" + output.sentData);
    }

    @SuppressWarnings("unchecked")
    private static List<Sample> samples(String room, BlockPos pos) {
        try {
            // Inspect actual production records; never replace record/consume or mirror the sampler.
            Field field = StressEvaluationRegistry.class.getDeclaredField("DATA");
            field.setAccessible(true);
            Map<String, Map<Long, List<Sample>>> data = (Map<String, Map<Long, List<Sample>>>) field.get(null);
            return List.copyOf(data.getOrDefault(room, Map.of()).getOrDefault(pos.asLong(), List.of()));
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Cannot inspect the production stress samples", failure);
        }
    }

    private static void assertSample(GameTestHelper helper, Sample sample, StressOutputBlockEntity output,
                                     float capacity, float stress, float rpm) {
        assertFloat(helper, sample.capacity(), capacity, "Recorded actual capacity SU");
        assertFloat(helper, sample.stress(), stress, "Recorded actual stress SU");
        assertFloat(helper, sample.virtualCapacity(), 0, "Passive output sample must never invent virtual capacity");
        assertFloat(helper, sample.speed(), rpm, "Recorded absolute theoretical RPM");
        helper.assertTrue(sample.type() == StressEvaluationRegistry.SampleType.OUTPUT,
                "RoomCode sampling must retain OUTPUT classification");
        helper.assertTrue(output.network.equals(sample.networkId()), "Sampling must retain the real network id");
    }

    private static void assertFloat(GameTestHelper helper, float actual, float expected, String message) {
        helper.assertTrue(Math.abs(actual - expected) < 1e-5, message + ": expected=" + expected + ", actual=" + actual);
    }

    /** Only observes sends and exposes inherited packet methods; all business behavior stays production code. */
    private static final class ProbeOutput extends StressOutputBlockEntity {
        private int sentData;

        private ProbeOutput(BlockPos pos, BlockState state) {
            super(pos, state);
        }

        @Override
        public void sendData() {
            sentData++;
            super.sendData();
        }

        private CompoundTag writePacket(HolderLookup.Provider registries) {
            CompoundTag tag = new CompoundTag();
            write(tag, registries, true);
            return tag;
        }

        private void readPacket(CompoundTag tag, HolderLookup.Provider registries) {
            read(tag, registries, true);
        }
    }
}
