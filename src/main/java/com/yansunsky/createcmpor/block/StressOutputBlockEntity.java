package com.yansunsky.createcmpor.block;

import com.yansunsky.createcmpor.init.ModBlockEntities;
import com.yansunsky.createcmpor.stress.StressEvaluationRegistry;
import com.simibubi.create.content.kinetics.KineticNetwork;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import com.simibubi.create.content.kinetics.base.IRotate.StressImpact;
import com.simibubi.create.content.kinetics.base.IRotate.SpeedLevel;
import com.simibubi.create.foundation.item.TooltipHelper;
import net.createmod.catnip.lang.LangBuilder;
import com.simibubi.create.foundation.blockEntity.behaviour.BlockEntityBehaviour;
import com.simibubi.create.foundation.utility.CreateLang;
import net.createmod.catnip.lang.Lang;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;

/**
 * 应力输出方块的方块实体（放置于压缩空间内部）。
 *
 * <p>与应力输入方块不同，本方块是<b>被动观察者</b>：
 * <ul>
 *     <li>继承 {@link KineticBlockEntity}（非 Generating），不提供任何转速或应力容量。</li>
 *     <li>接入现有应力网络后，通过 {@code getOrCreateNetwork()} 读取网络状态。</li>
 *     <li>不覆盖 {@code getGeneratedSpeed()} → 返回 0，不干扰网络。</li>
 *     <li>不覆盖 {@code calculateAddedStressCapacity()} → 返回 0，不贡献容量。</li>
 *     <li>不覆盖 {@code calculateStressApplied()} → 返回 0，不施加消耗。</li>
 * </ul>
 *
 * <p>评估期每秒采样网络的 capacity 和 stress（virtualCapacity=0），
 * 采样类型标记为 {@link StressEvaluationRegistry.SampleType#OUTPUT}。
 * 评估结束后，OUTPUT 类型的采样聚合计算工厂的 output 可提供应力。
 */
public class StressOutputBlockEntity extends KineticBlockEntity {

    private String roomCode;
    private int sampleCooldown = 0;

    // Client animation only; the inherited kinetic fields/NBT remain authoritative.
    private float stressDialState;
    private float previousStressDialState;
    private float speedDialState;
    private float previousSpeedDialState;

    public StressOutputBlockEntity(BlockPos pos, BlockState state) {
        super(ModBlockEntities.STRESS_OUTPUT.get(), pos, state);
    }

    @Override
    public void addBehaviours(List<BlockEntityBehaviour> behaviours) {
        super.addBehaviours(behaviours);
    }

    public void bindEvaluation(String roomCode) {
        this.roomCode = roomCode;
        setChanged();
//        CreateCMPOR.LOGGER.info("[CreateCMPOR] stress_output @{} 绑定评估 room={} active={} hasNetwork={}",
//                worldPosition, roomCode, isActive(), hasNetwork());
    }

    @Override
    public void tick() {
        super.tick();
        if (level != null && level.isClientSide()) {
            previousStressDialState = stressDialState;
            previousSpeedDialState = speedDialState;
            stressDialState = Mth.lerp(0.25f, stressDialState, getStressDialTarget());
            speedDialState = Mth.lerp(0.25f, speedDialState, getSpeedDialTarget());
        }
        if (level == null || level.isClientSide())
            return;
        if (!isActive() || roomCode == null)
            return;
        // Phase 1 已剥离旧外部评估主线，不再查询旧评估注册表。
        // 后续平行房间评估会由 EvaluationManager 控制 roomCode 生命周期；当前只以 roomCode 存在作为采样开关。
        if (--sampleCooldown > 0)
            return;
        sampleCooldown = 20;

        KineticNetwork net = getOrCreateNetwork();
        if (net == null) {
//            CreateCMPOR.LOGGER.info("[CreateCMPOR] stress_output @{} room={} 暂无应力网络，跳过本次采样",
//                    worldPosition, roomCode);
            return;
        }

        float netCapacity = net.calculateCapacity();
        float netStress = net.calculateStress();
        float speed = Math.abs(getTheoreticalSpeed());

//        CreateCMPOR.LOGGER.info("[CreateCMPOR] stress_output @{} room={} netId={} 采样: netCap={} netStress={} virtualCap=0 speed={}",
//                worldPosition, roomCode, this.network, netCapacity, netStress, speed);

        StressEvaluationRegistry.record(roomCode, worldPosition.asLong(),
                new StressEvaluationRegistry.Sample(netCapacity, netStress, 0f, speed,
                        this.network, StressEvaluationRegistry.SampleType.OUTPUT));
    }

    @Override
    public void updateFromNetwork(float maxStress, float currentStress, int networkSize) {
        float previousCapacity = capacity;
        float previousStress = stress;
        boolean wasOverStressed = overStressed;
        super.updateFromNetwork(maxStress, currentStress, networkSize);
        // The base class already sends on overload transitions, but not ordinary load changes.
        if (level != null && !level.isClientSide() && wasOverStressed == overStressed
                && (Float.compare(previousCapacity, capacity) != 0 || Float.compare(previousStress, stress) != 0))
            sendData();
    }

    public float getNetworkCapacity() {
        return hasNetwork() ? capacity : 0;
    }

    public float getNetworkStress() {
        return hasNetwork() ? stress : 0;
    }

    public float getRemainingCapacity() {
        return Math.max(0, getNetworkCapacity() - getNetworkStress());
    }

    public float getStressDialTarget() {
        if (!hasNetwork())
            return 0;
        if (isOverStressed())
            return 1;
        return capacity > 0 ? Mth.clamp(stress / capacity, 0, 1) : 0;
    }

    public float getSpeedDialTarget() {
        return hasNetwork() ? Mth.clamp(Math.abs(getSpeed()) / 256f, 0, 1) : 0;
    }

    public float getStressDialState(float partialTicks) {
        return Mth.lerp(partialTicks, previousStressDialState, stressDialState);
    }

    public float getSpeedDialState(float partialTicks) {
        return Mth.lerp(partialTicks, previousSpeedDialState, speedDialState);
    }

    @Override
    public boolean addToGoggleTooltip(List<Component> tooltip, boolean isPlayerSneaking) {
        float networkCapacity = getNetworkCapacity();
        float networkStress = getNetworkStress();
        float actualRpm = hasNetwork() ? Math.abs(getSpeed()) : 0;
        double load = networkCapacity > 0 ? networkStress / (double) networkCapacity : 0;
        StressImpact impact = StressImpact.of(load);
        CreateLang.translate("gui.gauge.info_header").forGoggles(tooltip);
        CreateLang.translate("gui.stressometer.title").style(ChatFormatting.GRAY).forGoggles(tooltip);
        if (!StressImpact.isEnabled()) {
            addInstrumentTooltip(tooltip, "stress_disabled", ChatFormatting.GOLD);
        } else if (networkCapacity > 0) {
            // Use Create's level bar and colours while retaining fractional percentages.
            CreateLang.text(TooltipHelper.makeProgressBar(3, Math.min(impact.ordinal() + 1, 3)))
                    .translate("tooltip.stressImpact." + Lang.asId(impact.name()))
                    .text(" (").add(CreateLang.number(100d * load)).text("%) ")
                    .style(impact.getRelativeColor()).forGoggles(tooltip);
        } else {
            CreateLang.text(TooltipHelper.makeProgressBar(3, 0))
                    .add(Lang.builder("createcmpor").translate("tooltip.stress_output.load_unavailable"))
                    .style(ChatFormatting.DARK_GRAY).forGoggles(tooltip);
        }
        CreateLang.translate("gui.stressometer.capacity").style(ChatFormatting.GRAY).forGoggles(tooltip);
        LangBuilder su = CreateLang.translate("generic.unit.stress");
        CreateLang.number(getRemainingCapacity()).add(su)
                .style(networkCapacity > 0 ? impact.getRelativeColor() : ChatFormatting.DARK_GRAY)
                .text(ChatFormatting.GRAY, " / ")
                .add(CreateLang.number(networkCapacity).add(su).style(ChatFormatting.DARK_GRAY))
                .forGoggles(tooltip, 1);
        addInstrumentTooltip(tooltip, "used", ChatFormatting.GRAY,
                CreateLang.number(networkStress).add(su).style(ChatFormatting.AQUA).component());
        tooltip.add(Component.empty());
        CreateLang.translate("gui.speedometer.title").style(ChatFormatting.GRAY).forGoggles(tooltip);
        SpeedLevel.getFormattedSpeedText(actualRpm, isOverStressed()).forGoggles(tooltip);
        if (!hasNetwork()) {
            addInstrumentTooltip(tooltip, "no_network", ChatFormatting.DARK_GRAY);
        } else {
            if (networkCapacity <= 0)
                addInstrumentTooltip(tooltip, "no_capacity", ChatFormatting.GOLD);
            if (isOverStressed())
                addInstrumentTooltip(tooltip, "overstressed", ChatFormatting.RED);
            else if (actualRpm == 0)
                addInstrumentTooltip(tooltip, "stopped", ChatFormatting.GRAY);
        }
        return true;
    }

    private static void addInstrumentTooltip(List<Component> tooltip, String key, ChatFormatting color,
                                             Object... args) {
        Lang.builder("createcmpor").translate("tooltip.stress_output." + key, args)
                .style(color).forGoggles(tooltip, 1);
    }

    public boolean isActive() {
        return getBlockState().getValue(StressOutputBlock.ACTIVE);
    }

    public void onActiveChanged() {
        // 被动观察者无需刷新发电，但触发一次方块更新让网络重新验证
        setChanged();
    }

    @Override
    protected void write(CompoundTag tag, HolderLookup.Provider registries, boolean clientPacket) {
        super.write(tag, registries, clientPacket);
        if (roomCode != null)
            tag.putString("RoomCode", roomCode);
    }

    @Override
    protected void read(CompoundTag tag, HolderLookup.Provider registries, boolean clientPacket) {
        super.read(tag, registries, clientPacket);
        this.roomCode = tag.contains("RoomCode") ? tag.getString("RoomCode") : null;
    }
}
