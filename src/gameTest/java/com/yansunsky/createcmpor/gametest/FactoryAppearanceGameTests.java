package com.yansunsky.createcmpor.gametest;

import com.yansunsky.createcmpor.block.FactoryBlock;
import com.yansunsky.createcmpor.block.FactoryBlockEntity;
import com.yansunsky.createcmpor.block.IOExtensionBlock;
import com.yansunsky.createcmpor.block.IOExtensionBlockEntity;
import com.yansunsky.createcmpor.init.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.context.DirectionalPlaceContext;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.List;

/** Appearance interactions use real factory states, Create materials and Create wrench dispatch. */
@GameTestHolder("createcmpor")
@PrefixGameTestTemplate(false)
public final class FactoryAppearanceGameTests {
    private static final BlockPos FACTORY = new BlockPos(2, 2, 2);
    private static final String[] MATERIALS = {"brass_casing", "andesite_casing", "framed_glass"};
    private static final Direction[] SIDES = {Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST};

    private FactoryAppearanceGameTests() {
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void legacy_defaults_and_new_placement_keep_distinct_appearances(GameTestHelper helper) {
        var block = ModBlocks.FACTORY.get();
        assertAppearance(helper, block.defaultBlockState(), true, false, false);
        assertOnlyBottomSwitch(helper, block.defaultBlockState(), true);
        helper.assertTrue(FactoryBlock.BRASS_BASE.getName().equals("brass"),
                "Resources and saved states must share the brass property name");
        BlockState placed = displayState(helper);
        assertAppearance(helper, placed, false, false, false);
        assertOnlyBottomSwitch(helper, placed, true);
        helper.setBlock(FACTORY, placed);
        helper.assertTrue(helper.getBlockEntity(FACTORY) instanceof FactoryBlockEntity,
                "New display placement must still create a factory block entity");
        helper.succeed();
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void transparent_base_collision_preserves_full_selection(GameTestHelper helper) {
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        BlockPos absolute = helper.absolutePos(FACTORY);
        for (String material : new String[]{null, "brass_casing", "andesite_casing", "framed_glass"}) {
            helper.setBlock(FACTORY, displayState(helper));
            if (material != null) {
                applyMaterial(helper, player, material);
            }
            boolean transparent = "framed_glass".equals(material);
            for (int base = 0; base < (transparent ? 2 : 1); base++) {
                if (base == 1) {
                    useWrench(helper, player, Direction.DOWN, false);
                }
                BlockState state = helper.getBlockState(FACTORY);
                VoxelShape collision = state.getCollisionShape(helper.getLevel(), absolute, CollisionContext.of(player));
                boolean empty = transparent && base == 0;
                VoxelShape expected = transparent
                        ? (empty ? Shapes.empty() : Shapes.box(0, 0, 0, 1, 3.0 / 16.0, 1))
                        : Shapes.block();
                helper.assertTrue(!Shapes.joinIsNotEmpty(collision, expected, BooleanOp.NOT_SAME)
                                && !Shapes.joinIsNotEmpty(state.getCollisionShape(helper.getLevel(), absolute),
                                expected, BooleanOp.NOT_SAME),
                        "Context and cached collision queries must match the visible base: " + material + "/" + base);
                double travel = collision.collide(Direction.Axis.X, new AABB(-0.8, 0.1, 0.2, -0.2, 0.9, 0.8), 2);
                helper.assertTrue(empty ? travel == 2 : travel < 2,
                        "Only a transparent factory without its base may allow passage below 3px: " + material);
                double upperTravel = collision.collide(Direction.Axis.X,
                        new AABB(-0.8, 0.25, 0.2, -0.2, 0.9, 0.8), 2);
                helper.assertTrue(transparent ? upperTravel == 2 : upperTravel < 2,
                        "Transparent miniature contents must remain non-colliding above the base: " + material);
                helper.assertTrue(!Shapes.joinIsNotEmpty(state.getShape(helper.getLevel(), absolute),
                                Shapes.block(), BooleanOp.NOT_SAME),
                        "Every appearance must retain a complete selection cube: " + material);
                for (Direction face : Direction.values()) {
                    Vec3 center = Vec3.atCenterOf(absolute);
                    Vec3 start = center.add(Vec3.atLowerCornerOf(face.getNormal()).scale(0.75));
                    BlockHitResult hit = helper.getLevel().clip(new ClipContext(start, center,
                            ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
                    helper.assertTrue(hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(absolute)
                                    && hit.getDirection() == face,
                            "All six faces must remain selectable: " + material + "/" + base + "/" + face);
                }
            }
        }
        helper.succeed();
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void transparent_base_supports_entity_and_releases_it_when_hidden(GameTestHelper helper) {
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        helper.setBlock(FACTORY, displayState(helper));
        applyMaterial(helper, player, "framed_glass");
        BlockPos absolute = helper.absolutePos(FACTORY);
        useWrench(helper, player, Direction.DOWN, false);

        ItemEntity item = new ItemEntity(helper.getLevel(), absolute.getX() + 0.5,
                absolute.getY() + 0.75, absolute.getZ() + 0.5,
                new ItemStack(ModBlocks.FACTORY.get().asItem()));
        item.move(MoverType.SELF, new Vec3(0, -1, 0));
        helper.assertTrue(Math.abs(item.getBoundingBox().minY - (absolute.getY() + 3.0 / 16.0)) < 1.0e-7,
                "An entity must land on the enabled base at exactly 3px, without standing on miniature contents");

        item.setPos(absolute.getX() - 0.25, absolute.getY() + 0.5, absolute.getZ() + 0.5);
        item.move(MoverType.SELF, new Vec3(1.5, 0, 0));
        helper.assertTrue(Math.abs(item.getX() - (absolute.getX() + 1.25)) < 1.0e-7,
                "An entity above the base must cross the transparent miniature freely");

        useWrench(helper, player, Direction.DOWN, false);
        item.setPos(absolute.getX() + 0.5, absolute.getY() + 0.75, absolute.getZ() + 0.5);
        item.move(MoverType.SELF, new Vec3(0, -1, 0));
        helper.assertTrue(Math.abs(item.getBoundingBox().minY - (absolute.getY() - 0.25)) < 1.0e-7,
                "Hiding the base with the wrench must immediately remove its entity collision");
        helper.succeed();
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void materials_reset_ports_and_preserve_factory_data(GameTestHelper helper) {
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        for (int appearanceBits = 0; appearanceBits < 8; appearanceBits++) {
            for (String material : MATERIALS) {
                int target = material.equals("andesite_casing") ? 1 : material.equals("framed_glass") ? 2 : 4;
                if (appearanceBits == target) {
                    continue; // Applying the same material keeps the player's existing port settings.
                }
                helper.setBlock(FACTORY, withShaftBits(withAppearanceBits(displayState(helper), appearanceBits), 63));
                FactoryBlockEntity factory = helper.getBlockEntity(FACTORY);
                String roomCode = "appearance-" + appearanceBits + "-" + material;
                factory.setRoomCode(roomCode);
                BlockState after = applyMaterial(helper, player, material);
                assertAppearance(helper, after, material.equals("andesite_casing"),
                        material.equals("framed_glass"), material.equals("brass_casing"));
                assertOnlyBottomSwitch(helper, after, material.equals("brass_casing"));
                helper.assertTrue(helper.getBlockEntity(FACTORY) == factory && roomCode.equals(factory.getRoomCode()),
                        "Changing appearance must preserve the factory entity and room binding");
            }
        }
        helper.succeed();
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void sneak_wrench_restores_bottom_port_before_dropping_factory_nbt(GameTestHelper helper) {
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        for (int appearanceBits = 1; appearanceBits < 8; appearanceBits++) {
            helper.setBlock(FACTORY, withShaftBits(withAppearanceBits(displayState(helper), appearanceBits), 63));
            FactoryBlockEntity factory = helper.getBlockEntity(FACTORY);
            String roomCode = "wrench-appearance-" + appearanceBits;
            factory.setRoomCode(roomCode);
            useWrench(helper, player, Direction.NORTH, true);
            BlockState restored = helper.getBlockState(FACTORY);
            assertAppearance(helper, restored, false, false, false);
            assertOnlyBottomSwitch(helper, restored, true);
            helper.assertTrue(helper.getBlockEntity(FACTORY) == factory && roomCode.equals(factory.getRoomCode()),
                    "The first sneak wrench must retain the factory and its NBT");
            helper.assertTrue(factoryDrops(helper).isEmpty(), "Removing an appearance must not drop the factory");
            useWrench(helper, player, Direction.NORTH, true);
            helper.assertTrue(helper.getBlockState(FACTORY).isAir(),
                    "The second sneak wrench on default display must remove the factory");
            List<ItemEntity> drops = factoryDrops(helper);
            helper.assertTrue(drops.size() == 1, "Dismantling must drop exactly one factory");
            CustomData data = drops.getFirst().getItem().get(DataComponents.BLOCK_ENTITY_DATA);
            helper.assertTrue(data != null && roomCode.equals(data.copyTag().getString("room_code")),
                    "The dismantled factory item must carry its existing room NBT");
            drops.getFirst().discard();
        }
        helper.succeed();
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void newly_encased_factory_starts_closed_and_up_never_opens_down(GameTestHelper helper) {
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        helper.setBlock(FACTORY, displayState(helper));
        helper.assertTrue(helper.getBlockState(FACTORY).getValue(FactoryBlock.SHAFT_DOWN),
                "The real material path must start from the display's default open bottom");
        applyMaterial(helper, player, "andesite_casing");
        assertOnlyBottomSwitch(helper, helper.getBlockState(FACTORY), false);
        useWrench(helper, player, Direction.UP, false);
        BlockState topOpen = helper.getBlockState(FACTORY);
        helper.assertTrue(topOpen.getValue(FactoryBlock.SHAFT_UP) && !topOpen.getValue(FactoryBlock.SHAFT_DOWN),
                "A newly encased factory must open only UP; display placement must not leave DOWN open");
        useWrench(helper, player, Direction.UP, false);
        assertOnlyBottomSwitch(helper, helper.getBlockState(FACTORY), false);
        for (int pass = 0; pass < 2; pass++) {
            for (Direction clicked : Direction.values()) {
                BlockState before = helper.getBlockState(FACTORY);
                useWrench(helper, player, clicked, false);
                BlockState after = helper.getBlockState(FACTORY);
                assertAppearance(helper, after, true, false, false);
                for (Direction face : Direction.values()) {
                    boolean wasOpen = before.getValue(FactoryBlock.SHAFT_BY_FACE.get(face));
                    helper.assertTrue(after.getValue(FactoryBlock.SHAFT_BY_FACE.get(face))
                                    == (face == clicked ? !wasOpen : wasOpen),
                            "A wrench must change only the clicked face across axes: " + clicked + "/" + face);
                }
            }
        }
        assertOnlyBottomSwitch(helper, helper.getBlockState(FACTORY), false);
        for (String material : new String[]{null, "brass_casing"}) {
            helper.setBlock(FACTORY, displayState(helper));
            if (material != null) {
                applyMaterial(helper, player, material);
            }
            BlockState before = helper.getBlockState(FACTORY);
            for (Direction face : Direction.values()) {
                useWrench(helper, player, face, false);
                helper.assertTrue(helper.getBlockState(FACTORY).equals(before),
                        "Visible display appearances keep the fixed bottom connection: " + material + "/" + face);
            }
        }
        helper.succeed();
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void transparent_wrench_accepts_bottom_and_inclusive_three_pixel_band(GameTestHelper helper) {
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        helper.setBlock(FACTORY, displayState(helper));
        FactoryBlockEntity factory = helper.getBlockEntity(FACTORY);
        String roomCode = "transparent-wrench-roundtrip";
        factory.setRoomCode(roomCode);
        applyMaterial(helper, player, "framed_glass");
        assertOnlyBottomSwitch(helper, helper.getBlockState(FACTORY), false);
        List<BlockHitResult> accepted = new ArrayList<>();
        for (double coordinate : new double[]{0.001, 0.5, 0.999}) {
            accepted.add(hit(helper, Direction.DOWN, new Vec3(coordinate, 0, coordinate)));
        }
        for (Direction face : SIDES) {
            for (double y : new double[]{0, 3.0 / 16.0 - 1.0 / 4096.0, 3.0 / 16.0}) {
                accepted.add(hit(helper, face, facePoint(face, y)));
            }
        }
        for (BlockHitResult hit : accepted) {
            for (boolean open : new boolean[]{true, false}) {
                useWrench(helper, player, hit, false);
                BlockState after = helper.getBlockState(FACTORY);
                assertAppearance(helper, after, false, true, false);
                assertOnlyBottomSwitch(helper, after, open);
                helper.assertTrue(FactoryBlock.isShaftVisible(after, Direction.DOWN) == open
                                && FactoryBlock.isShaftFaceOpen(after, Direction.DOWN) == open,
                        "A valid transparent wrench hit must toggle both the base shaft and bottom interface");
                helper.assertTrue(helper.getBlockEntity(FACTORY) == factory && roomCode.equals(factory.getRoomCode()),
                        "Repeated transparent base changes must retain the factory and its room NBT");
            }
        }
        List<BlockHitResult> ignored = new ArrayList<>();
        for (Direction face : SIDES) {
            for (double y : new double[]{3.0 / 16.0 + 1.0 / 4096.0, 0.5, 1}) {
                ignored.add(hit(helper, face, facePoint(face, y)));
            }
        }
        ignored.add(hit(helper, Direction.UP, new Vec3(0.5, 1, 0.5)));
        ignored.add(hit(helper, Direction.UP, new Vec3(0.5, 3.0 / 16.0, 0.5)));
        for (boolean open : new boolean[]{false, true}) {
            if (helper.getBlockState(FACTORY).getValue(FactoryBlock.SHAFT_DOWN) != open) {
                useWrench(helper, player, Direction.DOWN, false);
            }
            BlockState before = helper.getBlockState(FACTORY);
            for (BlockHitResult hit : ignored) {
                useWrench(helper, player, hit, false);
                helper.assertTrue(helper.getBlockState(FACTORY).equals(before),
                        "UP and side hits above the inclusive 3px edge must be ignored: " + hit.getDirection()
                                + "/" + hit.getLocation().y);
            }
        }
        helper.assertTrue(helper.getBlockEntity(FACTORY) == factory && roomCode.equals(factory.getRoomCode()),
                "Rejected wrench hits must also retain factory data");
        helper.succeed();
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void shaft_predicates_ignore_residual_bits_outside_encased_form(GameTestHelper helper) {
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        var block = ModBlocks.FACTORY.get();
        BlockPos absolute = helper.absolutePos(FACTORY);
        for (String material : new String[]{null, "brass_casing", "andesite_casing", "framed_glass"}) {
            helper.setBlock(FACTORY, displayState(helper));
            BlockState appearance = material == null ? helper.getBlockState(FACTORY)
                    : applyMaterial(helper, player, material);
            for (int shaftBits = 0; shaftBits < 64; shaftBits++) {
                BlockState state = withShaftBits(appearance, shaftBits);
                for (Direction face : Direction.values()) {
                    boolean expected = "andesite_casing".equals(material)
                            ? state.getValue(FactoryBlock.SHAFT_BY_FACE.get(face))
                            : face == Direction.DOWN && (!"framed_glass".equals(material)
                                    || state.getValue(FactoryBlock.SHAFT_DOWN));
                    helper.assertTrue(block.hasShaftTowards(helper.getLevel(), absolute, state, face) == expected
                                    && FactoryBlock.isShaftFaceOpen(state, face) == expected
                                    && FactoryBlock.isShaftVisible(state, face) == expected,
                            "Kinetics, IO and both renderers must agree without leaking residual ports: "
                                    + material + "/" + shaftBits + "/" + face);
                }
                helper.assertTrue(block.getRotationAxis(state) == Direction.Axis.Y,
                        "Appearance changes must retain the existing nominal rotation axis");
            }
        }
        helper.succeed();
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void transparent_residual_ports_never_leak_into_io_extension_bfs(GameTestHelper helper) {
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        helper.setBlock(FACTORY, displayState(helper));
        BlockState transparent = applyMaterial(helper, player, "framed_glass");
        for (Direction face : Direction.values()) {
            helper.setBlock(FACTORY.relative(face), ModBlocks.IO_EXTENSION.get().defaultBlockState()
                    .setValue(IOExtensionBlock.AXIS, face.getAxis()));
        }
        for (int bits = 0; bits < 64; bits++) {
            BlockState state = withShaftBits(transparent, bits);
            helper.setBlock(FACTORY, state);
            for (Direction face : Direction.values()) {
                IOExtensionBlockEntity extension = helper.getBlockEntity(FACTORY.relative(face));
                List<BlockPos> reachable = extension.getReachableFactories();
                boolean connected = face == Direction.DOWN && state.getValue(FactoryBlock.SHAFT_DOWN);
                helper.assertTrue(connected
                                ? reachable.size() == 1 && reachable.contains(helper.absolutePos(FACTORY))
                                : reachable.isEmpty(),
                        "Only an enabled transparent bottom may be reached by the real IOExtension BFS: "
                                + bits + "/" + face);
            }
        }
        helper.succeed();
    }

    private static BlockState displayState(GameTestHelper helper) {
        return ModBlocks.FACTORY.get().getStateForPlacement(new DirectionalPlaceContext(helper.getLevel(),
                helper.absolutePos(FACTORY), Direction.NORTH, new ItemStack(ModBlocks.FACTORY.get()), Direction.UP));
    }

    private static BlockState withAppearanceBits(BlockState state, int bits) {
        return state.setValue(FactoryBlock.ENCASED, (bits & 1) != 0)
                .setValue(FactoryBlock.GLASS_SHELL, (bits & 2) != 0)
                .setValue(FactoryBlock.BRASS_BASE, (bits & 4) != 0);
    }

    private static BlockState withShaftBits(BlockState state, int bits) {
        Direction[] faces = Direction.values();
        for (int i = 0; i < faces.length; i++) {
            state = state.setValue(FactoryBlock.SHAFT_BY_FACE.get(faces[i]), (bits & (1 << i)) != 0);
        }
        return state;
    }

    private static void assertAppearance(GameTestHelper helper, BlockState state,
                                         boolean encased, boolean glass, boolean brass) {
        helper.assertTrue(state.is(ModBlocks.FACTORY.get())
                        && state.getValue(FactoryBlock.ENCASED) == encased
                        && state.getValue(FactoryBlock.GLASS_SHELL) == glass
                        && state.getValue(FactoryBlock.BRASS_BASE) == brass,
                "Unexpected factory appearance: " + state);
    }

    private static void assertOnlyBottomSwitch(GameTestHelper helper, BlockState state, boolean bottomOpen) {
        for (Direction face : Direction.values()) {
            helper.assertTrue(state.getValue(FactoryBlock.SHAFT_BY_FACE.get(face))
                            == (face == Direction.DOWN && bottomOpen),
                    "Appearance transition must reset all ports, restoring only the requested bottom: " + state);
        }
    }

    private static ItemStack createStack(String path) {
        return new ItemStack(BuiltInRegistries.ITEM.get(ResourceLocation.fromNamespaceAndPath("create", path)));
    }

    private static BlockState applyMaterial(GameTestHelper helper, Player player, String material) {
        ItemStack stack = createStack(material);
        stack.setCount(3);
        helper.assertTrue(!stack.isEmpty(), "Create material must exist in the test registry: " + material);
        player.setShiftKeyDown(false);
        player.setItemInHand(InteractionHand.MAIN_HAND, stack);
        helper.getBlockState(FACTORY).useItemOn(stack, helper.getLevel(), player, InteractionHand.MAIN_HAND,
                hit(helper, Direction.NORTH, facePoint(Direction.NORTH, 0.5)));
        helper.assertTrue(stack.getCount() == 3, "Appearance materials must not be consumed: " + material);
        return helper.getBlockState(FACTORY);
    }

    private static void useWrench(GameTestHelper helper, Player player, Direction face, boolean sneaking) {
        double y = face == Direction.DOWN ? 0 : face == Direction.UP ? 1 : 0.5;
        useWrench(helper, player, hit(helper, face, facePoint(face, y)), sneaking);
    }

    private static void useWrench(GameTestHelper helper, Player player, BlockHitResult hit, boolean sneaking) {
        ItemStack wrench = createStack("wrench");
        player.setShiftKeyDown(sneaking);
        player.setItemInHand(InteractionHand.MAIN_HAND, wrench);
        var result = wrench.useOn(new UseOnContext(player, InteractionHand.MAIN_HAND, hit));
        helper.assertTrue(result.consumesAction(), "The real Create wrench must handle the factory interaction");
    }

    private static BlockHitResult hit(GameTestHelper helper, Direction face, Vec3 local) {
        BlockPos absolute = helper.absolutePos(FACTORY);
        return new BlockHitResult(Vec3.atLowerCornerOf(absolute).add(local), face, absolute, false);
    }

    private static Vec3 facePoint(Direction face, double y) {
        return new Vec3(face == Direction.WEST ? 0 : face == Direction.EAST ? 1 : 0.5,
                y, face == Direction.NORTH ? 0 : face == Direction.SOUTH ? 1 : 0.5);
    }

    private static List<ItemEntity> factoryDrops(GameTestHelper helper) {
        return helper.getLevel().getEntitiesOfClass(ItemEntity.class,
                new AABB(helper.absolutePos(FACTORY)).inflate(1.5),
                entity -> entity.getItem().is(ModBlocks.FACTORY.get().asItem()));
    }
}
