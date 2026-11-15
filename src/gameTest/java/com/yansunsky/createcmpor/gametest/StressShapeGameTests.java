package com.yansunsky.createcmpor.gametest;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueBoxTransform;
import com.yansunsky.createcmpor.block.StressInputBlock;
import com.yansunsky.createcmpor.block.StressInputBlockEntity;
import com.yansunsky.createcmpor.block.StressOutputBlock;
import com.yansunsky.createcmpor.init.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** Collision and real outline-ray checks; visual input acceptance remains a client check. */
@GameTestHolder("createcmpor")
@PrefixGameTestTemplate(false)
public final class StressShapeGameTests {
    private static final BlockPos SUBJECT = new BlockPos(2, 2, 2);

    private StressShapeGameTests() {
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void input_outline_and_player_collision_match_motor(GameTestHelper helper) {
        BlockPos pos = helper.absolutePos(SUBJECT);
        var context = CollisionContext.of(helper.makeMockPlayer(GameType.CREATIVE));
        AABB fallingPlayer = new AABB(.2, 2, .2, .8, 3.8, .8);
        for (Direction facing : Direction.values()) {
            BlockState motor = AllBlocks.CREATIVE_MOTOR.getDefaultState().setValue(StressInputBlock.FACING, facing);
            VoxelShape expectedOutline = motor.getShape(helper.getLevel(), pos, context);
            VoxelShape expectedCollision = motor.getCollisionShape(helper.getLevel(), pos, context);
            for (boolean active : new boolean[]{false, true}) {
                BlockState state = ModBlocks.STRESS_INPUT.get().defaultBlockState()
                        .setValue(StressInputBlock.FACING, facing).setValue(StressInputBlock.ACTIVE, active);
                helper.setBlock(SUBJECT, state);
                assertSameShape(helper, state.getShape(helper.getLevel(), pos, context), expectedOutline,
                        "Input outline must match motor: " + facing + "/" + active);
                VoxelShape collision = state.getCollisionShape(helper.getLevel(), pos, context);
                assertSameShape(helper, collision, expectedCollision,
                        "Input player collision must match motor: " + facing + "/" + active);
                double feet = 2 + collision.collide(Direction.Axis.Y, fallingPlayer, -2);
                double expectedFeet = 2 + expectedCollision.collide(Direction.Axis.Y, fallingPlayer, -2);
                helper.assertTrue(Math.abs(feet - expectedFeet) < 1e-7,
                        "Standing height must match motor: " + facing + "/" + active);
                if (facing.getAxis().isHorizontal())
                    helper.assertTrue(Math.abs(feet - 13 / 16d) < 1e-7,
                            "Horizontal input standing height must be 13/16, not a full block");
            }
        }
        helper.succeed();
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void output_shell_panels_and_through_shaft_follow_all_six_facings(GameTestHelper helper) {
        BlockPos pos = helper.absolutePos(SUBJECT);
        var player = helper.makeMockPlayer(GameType.CREATIVE);
        var context = CollisionContext.of(player);
        AABB fallingPlayer = new AABB(.2, 2, .2, .8, 3.8, .8);
        int checked = 0;
        JsonObject variants = outputModelVariants(helper);
        for (Direction shaft : Direction.values()) {
            // Independent world-facing truth: canonical SOUTH panel, rotated only around Y.
            Direction front = switch (shaft) {
                case DOWN, EAST -> Direction.SOUTH;
                case UP, WEST -> Direction.NORTH;
                case NORTH -> Direction.EAST;
                case SOUTH -> Direction.WEST;
            };
            for (boolean active : new boolean[]{false, true}) {
                String label = shaft + "/" + active;
                JsonObject variant = variants.getAsJsonObject("facing=" + shaft.getSerializedName() + ",powered=" + active);
                helper.assertTrue(variant != null, "Output blockstate must define " + label);
                String model = "createcmpor:block/stress_output/"
                        + (shaft.getAxis() == Direction.Axis.Y ? "vertical" : "horizontal");
                int expectedY = switch (shaft) {
                    case DOWN, EAST -> 0;
                    case UP, WEST -> 180;
                    case NORTH -> 270;
                    case SOUTH -> 90;
                };
                helper.assertTrue(variant.get("model").getAsString().equals(model)
                                && (!variant.has("x") || variant.get("x").getAsInt() == 0)
                                && (!variant.has("y") ? 0 : variant.get("y").getAsInt()) == expectedY,
                        "Actual model JSON must use the upright canonical rotation: " + label);
                BlockState state = ModBlocks.STRESS_OUTPUT.get().defaultBlockState()
                        .setValue(StressOutputBlock.FACING, shaft).setValue(StressOutputBlock.ACTIVE, active);
                helper.setBlock(SUBJECT, state);
                VoxelShape outline = state.getShape(helper.getLevel(), pos, context);
                VoxelShape collision = state.getCollisionShape(helper.getLevel(), pos, context);
                assertSameShape(helper, collision, outline, "Output player collision/outline: " + label);
                helper.assertTrue(ModBlocks.STRESS_OUTPUT.get().getRotationAxis(state) == shaft.getAxis(),
                        "Output rotation axis must follow shaft: " + label);
                for (Direction side : Direction.values())
                    helper.assertTrue(ModBlocks.STRESS_OUTPUT.get().hasShaftTowards(helper.getLevel(), pos, state, side)
                                    == (side.getAxis() == shaft.getAxis()),
                            "Only both ends of the through shaft may connect: " + label + "/" + side);

                // Probe both sides of each shell/panel boundary, rather than copying shape boxes.
                outputProbe(helper, outline, front, 2.5, 3, 1.5, true, "back of shell", label);
                outputProbe(helper, outline, front, 2.5, 3, .5, false, "behind shell", label);
                outputProbe(helper, outline, front, 2.5, 3, 8, true, "inside shell side", label);
                outputProbe(helper, outline, front, 1.5, 3, 8, false, "outside shell side", label);
                for (double height : new double[]{2.5, 13.5})
                    outputProbe(helper, outline, front, 1.5, height, 14.5, true, "upright panel", label);
                for (double height : new double[]{1.5, 14.5})
                    outputProbe(helper, outline, front, 1.5, height, 14.5, false, "beyond panel height", label);
                outputProbe(helper, outline, front, .5, 3, 14.5, false, "outside panel width", label);
                outputProbe(helper, outline, front, 1.5, 3, 15.5, false, "beyond panel front", label);
                if (shaft.getAxis() == Direction.Axis.Y) {
                    outputProbe(helper, outline, front, 8, .5, 8, true, "lower shaft tip", label);
                    outputProbe(helper, outline, front, 8, 15.5, 8, true, "upper shaft tip", label);
                    outputProbe(helper, outline, front, 5.5, 1.5, 8, true, "vertical bearing", label);
                    outputProbe(helper, outline, front, 4.5, 1.5, 8, false, "outside vertical bearing", label);
                } else {
                    outputProbe(helper, outline, front, .5, 8, 8, true, "first shaft tip", label);
                    outputProbe(helper, outline, front, 15.5, 8, 8, true, "second shaft tip", label);
                    outputProbe(helper, outline, front, 1.5, 5.5, 8, true, "horizontal bearing", label);
                    outputProbe(helper, outline, front, 1.5, 4.5, 8, false, "outside horizontal bearing", label);
                    double feet = 2 + collision.collide(Direction.Axis.Y, fallingPlayer, -2);
                    helper.assertTrue(Math.abs(feet - 14 / 16d) < 1e-7,
                            "Horizontal output standing height must be 14/16: " + label);
                }
                double volume = collision.toAabbs().stream()
                        .mapToDouble(box -> box.getXsize() * box.getYsize() * box.getZsize()).sum();
                helper.assertTrue(volume > 0 && volume < 1,
                        "Output collision must leave empty space inside its block cell: " + label);
                for (double height : new double[]{3, 8, 13}) {
                    Vec3 start = outputModelPoint(front, 1.5, height, 32).add(Vec3.atLowerCornerOf(pos));
                    Vec3 end = outputModelPoint(front, 1.5, height, 8).add(Vec3.atLowerCornerOf(pos));
                    var hit = helper.getLevel().clip(new ClipContext(start, end, ClipContext.Block.OUTLINE,
                            ClipContext.Fluid.NONE, player));
                    Vec3 expected = outputModelPoint(front, 1.5, height, 15).add(Vec3.atLowerCornerOf(pos));
                    helper.assertTrue(hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos)
                                    && hit.getDirection() == front && hit.getLocation().distanceToSqr(expected) < 1e-10,
                            "Player outline ray must hit the upright panel at 15/16: " + label + "/" + height);
                }
                Vec3 cornerStart = outputModelPoint(front, .5, .5, 32).add(Vec3.atLowerCornerOf(pos));
                Vec3 cornerEnd = outputModelPoint(front, .5, .5, 8).add(Vec3.atLowerCornerOf(pos));
                var cornerHit = helper.getLevel().clip(new ClipContext(cornerStart, cornerEnd,
                        ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
                helper.assertTrue(cornerHit.getType() == HitResult.Type.MISS,
                        "Outline ray must pass through the empty shell corner: " + label);
                checked++;
            }
        }
        helper.assertTrue(checked == 12, "Must verify six output facings in both active states");
        helper.succeed();
    }

    @GameTest(template = "io_fixture", timeoutTicks = 100)
    public static void oblique_outline_rays_reach_the_input_speed_control(GameTestHelper helper) {
        BlockPos pos = helper.absolutePos(SUBJECT);
        var player = helper.makeMockPlayer(GameType.CREATIVE);
        int checked = 0;
        for (Direction facing : Direction.values()) {
            for (boolean active : new boolean[]{false, true}) {
                helper.setBlock(SUBJECT, ModBlocks.STRESS_INPUT.get().defaultBlockState()
                        .setValue(StressInputBlock.FACING, facing).setValue(StressInputBlock.ACTIVE, active));
                StressInputBlockEntity input = helper.getBlockEntity(SUBJECT);
                var slot = (ValueBoxTransform.Sided) input.generatedSpeed.getSlotPositioning();
                for (Direction side : Direction.values()) {
                    slot.fromSide(side);
                    if (!slot.shouldRender(helper.getLevel(), pos, input.getBlockState()))
                        continue;
                    Vec3 target = slot.getLocalOffset(helper.getLevel(), pos, input.getBlockState())
                            .add(Vec3.atLowerCornerOf(pos));
                    Vec3 diagonal = Vec3.atLowerCornerOf(side.getNormal())
                            .add(Vec3.atLowerCornerOf(facing.getNormal()));
                    var hit = helper.getLevel().clip(new ClipContext(target.add(diagonal.scale(2)),
                            target.subtract(diagonal.scale(.5)), ClipContext.Block.OUTLINE,
                            ClipContext.Fluid.NONE, player));
                    helper.assertTrue(hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos)
                                    && hit.getDirection() == side && input.generatedSpeed.testHit(hit.getLocation()),
                            "Oblique ray must reach the speed control: " + facing + "/" + side + "/" + active);
                    checked++;
                }
            }
        }
        helper.assertTrue(checked == 40, "Must check every visible control face in both active states");
        helper.succeed();
    }

    private static JsonObject outputModelVariants(GameTestHelper helper) {
        String path = "/assets/createcmpor/blockstates/stress_output.json";
        try (InputStream stream = StressShapeGameTests.class.getResourceAsStream(path)) {
            helper.assertTrue(stream != null, "Output blockstate JSON must be present on the runtime classpath");
            return JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8))
                    .getAsJsonObject().getAsJsonObject("variants");
        } catch (IOException failure) {
            throw new AssertionError("Cannot read output model variants", failure);
        }
    }

    private static Vec3 outputModelPoint(Direction front, double x, double y, double z) {
        Vec3 right = Vec3.atLowerCornerOf(front.getCounterClockWise().getNormal());
        Vec3 outward = Vec3.atLowerCornerOf(front.getNormal());
        return new Vec3(.5, y / 16d, .5).add(right.scale((x - 8) / 16d))
                .add(outward.scale((z - 8) / 16d));
    }

    private static void outputProbe(GameTestHelper helper, VoxelShape shape, Direction front,
                                    double x, double y, double z, boolean occupied, String probe, String label) {
        Vec3 point = outputModelPoint(front, x, y, z);
        VoxelShape sample = Shapes.create(new AABB(point.x - 1e-5, point.y - 1e-5, point.z - 1e-5,
                point.x + 1e-5, point.y + 1e-5, point.z + 1e-5));
        helper.assertTrue(Shapes.joinIsNotEmpty(shape, sample, BooleanOp.AND) == occupied,
                "Output probe " + probe + ": " + label);
    }

    private static void assertSameShape(GameTestHelper helper, VoxelShape actual, VoxelShape expected, String message) {
        helper.assertTrue(!Shapes.joinIsNotEmpty(actual, expected, BooleanOp.NOT_SAME), message);
    }
}
