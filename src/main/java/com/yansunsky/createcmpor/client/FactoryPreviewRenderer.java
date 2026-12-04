package com.yansunsky.createcmpor.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.yansunsky.createcmpor.Config;
import com.yansunsky.createcmpor.CreateCMPOR;
import com.yansunsky.createcmpor.block.FactoryBlock;
import com.yansunsky.createcmpor.block.FactoryBlockEntity;
import com.yansunsky.createcmpor.client.preview.ClientPreviewSync;
import com.yansunsky.createcmpor.client.preview.FactoryPreviewBaker;
import com.yansunsky.createcmpor.client.preview.PreviewBakeCache;
import com.yansunsky.createcmpor.client.preview.PreviewBaked;
import com.yansunsky.createcmpor.client.preview.PreviewRender;
import com.yansunsky.createcmpor.preview.PreviewDetail;
import com.yansunsky.createcmpor.preview.PreviewSnapshot;
import com.yansunsky.createcmpor.util.VirtualMachineErrors;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderFrameEvent;

import java.lang.ref.WeakReference;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.WeakHashMap;

/** World previews. FactoryRenderer calls this before its Flywheel early return. */
@EventBusSubscriber(modid = CreateCMPOR.MOD_ID, value = Dist.CLIENT)
public final class FactoryPreviewRenderer {
    private static final double MAX_DISTANCE_SQUARED = 32 * 32;
    private static final double FOCUS_DISTANCE_SQUARED = 5 * 5;
    private static final long DWELL_NS = 750_000_000L;
    private static final long STEP_NS = 450_000_000L;
    private static final long CACHE_FRAMES = 120;
    private static final Map<FactoryBlockEntity, Entry> ENTRIES = new WeakHashMap<>();
    private static long frame;
    private static Entry candidate;
    private static Entry owner;
    private static PreviewDetail ownerDetail;
    private static FactoryPreviewBaker.Job pending;

    private static final class Entry {
        final WeakReference<FactoryBlockEntity> factory;
        final PreviewSnapshot source;
        final PreviewDetail nativeDetail, baseline;
        final Map<PreviewDetail, PreviewBaked> baked = new EnumMap<>(PreviewDetail.class);
        final EnumSet<PreviewDetail> failed = EnumSet.noneOf(PreviewDetail.class);
        PreviewDetail stage, wanted;
        long seenFrame = -2, detailUseFrame, focusSince, lastLook, changedAt;
        boolean looking;

        Entry(FactoryBlockEntity be, PreviewSnapshot source) {
            this.factory = new WeakReference<>(be);
            this.source = source;
            nativeDetail = PreviewDetail.nativeDetail(source);
            boolean simple = source.nonAirCount() <= 512 && source.storedCellCount() <= 4096
                    && source.movingCount() <= 16 && source.entities().size() <= 4;
            baseline = simple ? nativeDetail : PreviewDetail.BLUR;
            stage = baseline;
        }

        PreviewDetail effective(PreviewDetail tier) {
            return tier.ordinal() > nativeDetail.ordinal() ? nativeDetail : tier;
        }

        PreviewBaked bestAtMost(PreviewDetail detail) {
            for (PreviewDetail tier = detail; ; tier = tier.lower()) {
                PreviewBaked mesh = baked.get(effective(tier));
                if (mesh != null || tier == PreviewDetail.BLUR) return mesh;
            }
        }

        void resetFocus() {
            looking = false;
            stage = baseline;
        }
    }

    private FactoryPreviewRenderer() {}

    @SubscribeEvent
    public static void afterFrame(RenderFrameEvent.Post event) {
        PreviewBakeCache.ensureLevel(Minecraft.getInstance().level);
        boolean itemFirst = (frame & 1) == 0;
        boolean itemWorked = itemFirst && PreviewBakeCache.advanceItemBake(!ClientSetup.previewsHidden());
        boolean worldWorked = advanceWorldBake(!itemWorked);
        if (!itemFirst) PreviewBakeCache.advanceItemBake(!worldWorked && !ClientSetup.previewsHidden());
        candidate = null;
        if (++frame % 60 == 0) {
            ENTRIES.entrySet().removeIf(it -> {
                FactoryBlockEntity be = it.getKey();
                Entry entry = it.getValue();
                if (be == null || be.isRemoved() || frame - entry.seenFrame > CACHE_FRAMES) return true;
                if (frame - entry.detailUseFrame > CACHE_FRAMES) {
                    entry.baked.remove(PreviewDetail.MEDIUM);
                    entry.baked.remove(PreviewDetail.HIGH);
                    entry.baked.remove(PreviewDetail.FULL);
                }
                return false;
            });
        }
    }

    private static boolean advanceWorldBake(boolean allowWork) {
        if (!visible()) {
            cancelPending();
            return false;
        }
        if (owner != null && (owner.seenFrame != frame || owner.wanted != ownerDetail || bakeLevel(owner) == null)) {
            cancelPending();
        }
        if (!allowWork) return false;
        if (owner == null && candidate != null && bakeLevel(candidate) != null) {
            owner = candidate;
            ownerDetail = owner.wanted;
        }
        if (owner == null) return false;
        Level level = bakeLevel(owner);
        if (level == null) {
            cancelPending();
            return false;
        }
        try {
            if (pending == null) pending = new FactoryPreviewBaker.Job(level, owner.source, ownerDetail);
            if (pending.advance()) {
                PreviewBaked baked = pending.result();
                if (baked != null) owner.baked.put(ownerDetail, baked);
                else owner.failed.add(ownerDetail);
                cancelPending();
            }
        } catch (Throwable error) {
            VirtualMachineErrors.rethrowIfPresent(error);
            owner.failed.add(ownerDetail);
            cancelPending();
            CreateCMPOR.LOGGER.warn("[Preview] World bake failed; keeping a lower detail preview", error);
        }
        return true;
    }

    private static Level bakeLevel(Entry entry) {
        FactoryBlockEntity be = entry.factory.get();
        return be != null && !be.isRemoved() && be.getPreviewSnapshot() == entry.source ? be.getLevel() : null;
    }

    private static boolean visible() {
        return !ClientSetup.previewsHidden() && Config.ENABLE_FACTORY_PREVIEW.get();
    }

    public static void render(FactoryBlockEntity be, PoseStack pose, MultiBufferSource buffers, int light) {
        if (!visible() || be.getBlockState().getValue(FactoryBlock.ENCASED)) return;
        Minecraft client = Minecraft.getInstance();
        Level level = be.getLevel();
        if (level == null || client.player == null) return;
        var mode = ClientSetup.previewMode();
        double distance = client.gameRenderer.getMainCamera().getPosition()
                .distanceToSqr(Vec3.atCenterOf(be.getBlockPos()));
        if (mode != ClientSetup.PreviewMode.FULL && mode != ClientSetup.PreviewMode.HIGH
                && distance > MAX_DISTANCE_SQUARED) return;
        PreviewSnapshot snapshot = be.getPreviewSnapshot();
        if (snapshot == null) {
            if (level == client.level) ClientPreviewSync.maybeRequest(be);
            return;
        }
        if (snapshot.nonAirCount() == 0) return;
        Entry entry = ENTRIES.get(be);
        if (entry == null || entry.source != snapshot) {
            entry = new Entry(be, snapshot);
            ENTRIES.put(be, entry);
        }
        if (entry.seenFrame + 1 < frame) entry.resetFocus();
        entry.seenFrame = frame;
        entry.wanted = null;

        PreviewDetail display, target;
        if (mode == ClientSetup.PreviewMode.ADAPTIVE) {
            boolean focused = level == client.level && client.screen == null && distance <= FOCUS_DISTANCE_SQUARED
                    && client.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
                    && hit.getBlockPos().equals(be.getBlockPos());
            target = adaptiveTarget(entry, focused, System.nanoTime());
            display = entry.stage;
        } else {
            display = target = mode.detail.ordinal() < entry.nativeDetail.ordinal() ? mode.detail : entry.nativeDetail;
        }
        if (target.ordinal() > PreviewDetail.LOW.ordinal() || display.ordinal() > PreviewDetail.LOW.ordinal()) {
            entry.detailUseFrame = frame;
        }
        PreviewBaked mesh = entry.bestAtMost(display);
        if (mesh == null && !entry.baked.containsKey(entry.effective(target)) && entry.baseline == PreviewDetail.BLUR
                && !entry.failed.contains(entry.effective(PreviewDetail.BLUR))
                && !entry.baked.containsKey(entry.effective(PreviewDetail.BLUR))) {
            // A new complex entry shows its smallest mesh while a manual high tier is prepared.
            target = PreviewDetail.BLUR;
        }
        request(entry, target);
        if (mesh != null) PreviewRender.render(pose, buffers, light, mesh);
    }

    private static PreviewDetail adaptiveTarget(Entry entry, boolean focused, long now) {
        if (!focused) {
            entry.looking = false;
            if (entry.stage == entry.baseline || now - entry.lastLook < STEP_NS || now - entry.changedAt < STEP_NS) {
                return entry.stage;
            }
            PreviewDetail lower = entry.stage.lower();
            while (lower != entry.baseline && entry.failed.contains(entry.effective(lower))) lower = lower.lower();
            if (entry.baked.containsKey(entry.effective(lower)) || entry.failed.contains(entry.effective(lower))) {
                entry.stage = lower;
                entry.changedAt = now;
                return entry.stage;
            }
            return lower;
        }
        if (!entry.looking) entry.focusSince = now;
        entry.looking = true;
        entry.lastLook = now;
        if (now - entry.focusSince < DWELL_NS || entry.stage == entry.nativeDetail
                || (!entry.baked.containsKey(entry.stage) && !entry.failed.contains(entry.stage))) return entry.stage;

        PreviewDetail next = entry.stage.higher();
        while (next != entry.nativeDetail && entry.failed.contains(entry.effective(next))) next = next.higher();
        if (entry.baked.containsKey(entry.effective(next)) && now - entry.changedAt >= STEP_NS) {
            entry.stage = next;
            entry.changedAt = now;
        }
        return next;
    }

    private static void request(Entry entry, PreviewDetail detail) {
        detail = entry.effective(detail);
        while (entry.failed.contains(detail)) {
            if (detail == PreviewDetail.BLUR) return;
            detail = entry.effective(detail.lower());
        }
        if (entry.baked.containsKey(detail)) return;
        entry.wanted = detail;
        if (candidate == null) candidate = entry;
    }

    static void stopFocusing() {
        cancelPending();
        candidate = null;
        ENTRIES.values().forEach(Entry::resetFocus);
    }

    private static void cancelPending() {
        if (pending != null) pending.close();
        pending = null;
        owner = null;
        ownerDetail = null;
    }

    public static void clear() {
        stopFocusing();
        ENTRIES.clear();
        PreviewBakeCache.clear();
    }
}
