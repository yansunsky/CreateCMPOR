package com.yansunsky.createcmpor.client;

import com.yansunsky.createcmpor.CreateCMPOR;
import dev.engine_room.flywheel.lib.model.baked.PartialModel;
import net.minecraft.resources.ResourceLocation;

/** Registered during client mod construction, before Flywheel's model registration event. */
public final class StressOutputPartials {
    public static final PartialModel STRESS_NEEDLE = PartialModel.of(
            ResourceLocation.fromNamespaceAndPath(CreateCMPOR.MOD_ID, "block/stress_output/stress_needle"));
    public static final PartialModel SPEED_NEEDLE = PartialModel.of(
            ResourceLocation.fromNamespaceAndPath(CreateCMPOR.MOD_ID, "block/stress_output/speed_needle"));

    private StressOutputPartials() {
    }

    public static void init() {
        // Trigger static registration while keeping strong references for resource reloads.
    }
}
