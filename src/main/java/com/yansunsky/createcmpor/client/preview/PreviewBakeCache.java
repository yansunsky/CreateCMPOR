package com.yansunsky.createcmpor.client.preview;

import com.yansunsky.createcmpor.Config;
import com.yansunsky.createcmpor.CreateCMPOR;
import com.yansunsky.createcmpor.block.FactoryBlockEntity;
import com.yansunsky.createcmpor.preview.PreviewDetail;
import com.yansunsky.createcmpor.preview.PreviewSnapshot;
import com.yansunsky.createcmpor.util.VirtualMachineErrors;
import net.createmod.catnip.animation.AnimationTickHolder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.Level;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Item previews use a bounded, tier-aware cache and a single resumable bake. Render thread only. */
public final class PreviewBakeCache {
    private static final int ITEM_CAPACITY = 32;
    private static final int IDENTITY_CAPACITY = 512;
    /** Same key as {@link FactoryBlockEntity}'s saved preview. */
    private static final String KEY_PREVIEW = "preview";
    private static final ItemSource MISSING = new ItemSource(0, null);

    private record ItemKey(long fingerprint, PreviewDetail tier) {}

    private record ItemSource(long fingerprint, PreviewDetail nativeDetail) {
        ItemKey key(PreviewDetail tier) {
            return new ItemKey(fingerprint, tier.ordinal() < nativeDetail.ordinal() ? tier : nativeDetail);
        }
    }

    // CustomData.hashCode() traverses NBT. Neither the identity table nor its values retain baked geometry.
    private static final Map<CustomData, ItemSource> RESOLVED = new IdentityHashMap<>();
    private static final Map<ItemKey, PreviewBaked> ITEMS = new LinkedHashMap<>(16, 0.75F, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<ItemKey, PreviewBaked> eldest) {
            return size() > ITEM_CAPACITY;
        }
    };
    private static final Set<ItemKey> FAILURES = Collections.newSetFromMap(new LinkedHashMap<>(16, 0.75F, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<ItemKey, Boolean> eldest) {
            return size() > ITEM_CAPACITY;
        }
    });
    private static long lastParseTick = Long.MIN_VALUE;
    private static Level lastLevel;
    private static FactoryPreviewBaker.Job itemJob;
    private static ItemKey itemJobKey;
    private static boolean itemJobSeen;

    private PreviewBakeCache() {}

    public static void ensureLevel(Level level) {
        if (level != lastLevel) {
            lastLevel = level;
            clear();
        }
    }

    public static PreviewBaked resolveItem(CustomData data, Level level, PreviewDetail requested) {
        ItemSource source = RESOLVED.get(data);
        PreviewSnapshot snapshot = null;
        if (source == null) {
            if (!claimParse()) return null;
            snapshot = readSnapshot(data);
            source = snapshot == null || snapshot.nonAirCount() == 0 ? MISSING
                    : new ItemSource(PreviewBaked.contentHash(snapshot), PreviewDetail.nativeDetail(snapshot));
            if (RESOLVED.size() >= IDENTITY_CAPACITY) RESOLVED.clear();
            RESOLVED.put(data, source);
        }
        if (source == MISSING) return null;

        ItemKey desired = source.key(requested);
        PreviewBaked mesh = ITEMS.get(desired);
        if (mesh != null) return mesh;
        ItemKey low = source.key(PreviewDetail.LOW);
        PreviewBaked fallback = low.tier().ordinal() <= desired.tier().ordinal() ? ITEMS.get(low) : null;
        ItemKey next = fallback == null && low.tier().ordinal() <= desired.tier().ordinal() && !FAILURES.contains(low)
                ? low : desired;
        if (FAILURES.contains(next)) return fallback;
        if (itemJob != null) {
            if (next.equals(itemJobKey)) itemJobSeen = true;
            return fallback;
        }
        if (snapshot == null) {
            if (!claimParse()) return fallback;
            snapshot = readSnapshot(data);
            if (snapshot == null) {
                RESOLVED.put(data, MISSING);
                return fallback;
            }
        }
        itemJob = new FactoryPreviewBaker.Job(level, snapshot, next.tier());
        itemJobKey = next;
        itemJobSeen = true;
        return fallback;
    }

    private static boolean claimParse() {
        long tick = AnimationTickHolder.getTicks(true);
        if (tick == lastParseTick) return false;
        lastParseTick = tick;
        return true;
    }

    public static boolean advanceItemBake(boolean allowWork) {
        if (itemJob == null) return false;
        if (!itemJobSeen || !Config.ENABLE_FACTORY_ITEM_PREVIEW.get()) {
            cancelItemBake();
            return false;
        }
        itemJobSeen = false;
        if (!allowWork) return false;
        try {
            if (!itemJob.advance()) return true;
            PreviewBaked baked = itemJob.result();
            if (baked == null) FAILURES.add(itemJobKey);
            else ITEMS.put(itemJobKey, baked);
        } catch (Throwable error) {
            VirtualMachineErrors.rethrowIfPresent(error);
            FAILURES.add(itemJobKey);
            CreateCMPOR.LOGGER.warn("[Preview] Item bake failed; keeping a lower detail preview", error);
        }
        cancelItemBake();
        return true;
    }

    public static void cancelItemBake() {
        if (itemJob != null) itemJob.close();
        itemJob = null;
        itemJobKey = null;
        itemJobSeen = false;
    }

    /**
     * 从物品携带的 BE NBT 里取 {@code preview} 子标签。
     *
     * <p>键名与 {@code FactoryBlockEntity.write/read} 一致（顶层 {@code preview}）。
     * 缺失/类型不符/版本不符一律返回 {@code null}——预览是纯装饰数据，静默降级。
     *
     * <p><b>为什么用已弃用的 {@code getUnsafe()}</b>：这里只读不写，而另一个非弃用入口
     * {@code copyTag()} 会<b>整份复制</b> BE NBT（工厂 NBT 含速率/pattern 表，可达数 KB）——
     * 对一条"每个物品第一次出现时走一次"的渲染路径不划算。物品的组件是不可变的，读到的 tag
     * 不会被别处就地改写（若将来有代码这么做，最坏后果是"预览滞后到下次换组件"，不崩、不影响存档）。
     */
    @SuppressWarnings("deprecation")
    private static PreviewSnapshot readSnapshot(CustomData data) {
        try {
            CompoundTag tag = data.getUnsafe();
            if (!tag.contains(KEY_PREVIEW, Tag.TAG_COMPOUND)) {
                return null;
            }
            return PreviewSnapshot.load(tag.getCompound(KEY_PREVIEW));
        } catch (RuntimeException error) {
            CreateCMPOR.LOGGER.debug("[预览] 物品预览快照解析失败，该物品只画机壳", error);
            return null;
        }
    }

    public static void clear() {
        cancelItemBake();
        ITEMS.clear();
        FAILURES.clear();
        RESOLVED.clear();
        lastParseTick = Long.MIN_VALUE;
        PreviewDynamicParts.clear();
    }
}
