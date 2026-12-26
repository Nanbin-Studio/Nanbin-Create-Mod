package com.Nanbin.Registry.RegBlock;

import com.Nanbin.mapping.DoorBlockExtension;
import com.Nanbin.mapping.TranslationProvider;
import com.Nanbin.Blocks.Blocks;
import org.jetbrains.annotations.Nullable;
import org.mtr.mapping.holder.*;
import org.mtr.mapping.mapper.DirectionHelper;
import org.mtr.mapping.mapper.TextHelper;
import org.mtr.mod.block.BlockPSDTop;
import org.mtr.mod.block.IBlock;

import java.util.List;

import static org.mtr.mod.Items.*;

public class BlockOrdinaryPSDCabDoor extends DoorBlockExtension {
    /** 正在执行“拆顶→拆门”的联动，防止互相触发递归。 */
    private static boolean linkingBreak = false;

    public BlockOrdinaryPSDCabDoor() {
        super(false, blockSettings -> blockSettings.nonOpaque());
    }

    @Override
    public void onPlaced2(World world, BlockPos pos, BlockState state, LivingEntity placer, ItemStack itemStack) {
        super.onPlaced2(world, pos, state, placer, itemStack);
        if (world.isClient() || isUpperHalf(state) || !isPairedOrdinaryDoor()) {
            return;
        }
        // 门放好后，自动在最上方补一块 MTR 的 psd_top，并刷成 PSD_GLASS 的 ROUTE 类型
        final BlockPos topPos = pos.up(2);
        final BlockState above = world.getBlockState(topPos);
        if (above.isAir()) {
            placeTop(world, topPos, world.getBlockState(pos.up()));
        } else if (above.getBlock().data instanceof BlockPSDTop) {
            applyTopState(world, topPos, above, world.getBlockState(pos.up()));
        }
    }

    /** 只有 ordinary_psd_cab_door 与上方 MTR 的 psd_top 建立联动；共用本类的 CRT 轿厢门不参与。 */
    private boolean isPairedOrdinaryDoor() {
        return this == Blocks.ORDINARY_PSD_CAB_DOOR.get().data;
    }

    @Override
    public void neighborUpdate2(BlockState state, World world, BlockPos pos, Block sourceBlock, BlockPos sourcePos, boolean moved) {
        super.neighborUpdate2(state, world, pos, sourceBlock, sourcePos, moved);
        if (world.isClient() || !isPairedOrdinaryDoor() || !isUpperHalf(state)) {
            return;
        }
        final BlockPos topPos = pos.up();
        if (!sourcePos.equals(topPos)) {
            return;
        }
        final BlockState topState = world.getBlockState(topPos);
        if (topState.getBlock().data instanceof BlockPSDTop) {
            // 上方放了 MTR 的 psd_top：按“MTR PSD_GLASS 上方”的同样类型同步（ROUTE）
            applyTopState(world, topPos, topState, state);
        } else if (sourceBlock.data instanceof BlockPSDTop && !linkingBreak) {
            // 上方的 MTR psd_top 被拆除/替换：整扇门（上下两半）一起拆掉
            linkingBreak = true;
            try {
                world.breakBlock(pos.down(), true);
            } finally {
                linkingBreak = false;
            }
        }
    }

    @Override
    public void afterBreak2(World world, PlayerEntity player, BlockPos pos, BlockState state, @Nullable BlockEntity blockEntity, ItemStack stack) {
        super.afterBreak2(world, player, pos, state, blockEntity, stack);
        if (world.isClient() || !isPairedOrdinaryDoor() || linkingBreak) {
            return;
        }
        final BlockPos topPos = isUpperHalf(state) ? pos.up() : pos.up(2);
        if (world.getBlockState(topPos).getBlock().data instanceof BlockPSDTop) {
            linkingBreak = true;
            try {
                world.breakBlock(topPos, true);
            } finally {
                linkingBreak = false;
            }
        }
    }

    /** 只同步朝向/左右/范围属性；PERSISTENT 与 ARROW_DIRECTION 保留给 MTR 的剪刀/刷子交互修改。 */
    private static void applyTopState(World world, BlockPos topPos, BlockState topState, BlockState upperDoorState) {
        final Direction facing = IBlock.getStatePropertySafe(upperDoorState, DirectionHelper.FACING);
        final BlockState desired = topState
                .with(new Property<>(DirectionHelper.FACING.data), facing.data)
                .with(new Property<>(IBlock.SIDE_EXTENDED.data), IBlock.EnumSide.SINGLE)
                .with(new Property<>(BlockPSDTop.AIR_LEFT.data), false)
                .with(new Property<>(BlockPSDTop.AIR_RIGHT.data), false);
        if (!desired.equals(topState)) {
            world.setBlockState(topPos, desired, 3);
        }
    }

    /** 自动补放 MTR 的 psd_top：默认 PERSISTENT=NONE（与刚放到 PSD_GLASS 上方的 MTR 吊板一致）。 */
    private static void placeTop(World world, BlockPos topPos, BlockState upperDoorState) {
        final Direction facing = IBlock.getStatePropertySafe(upperDoorState, DirectionHelper.FACING);
        final BlockState topState = org.mtr.mod.Blocks.PSD_TOP.get().getDefaultState()
                .with(new Property<>(BlockPSDTop.PERSISTENT.data), BlockPSDTop.EnumPersistent.NONE)
                .with(new Property<>(DirectionHelper.FACING.data), facing.data)
                .with(new Property<>(IBlock.SIDE_EXTENDED.data), IBlock.EnumSide.SINGLE)
                .with(new Property<>(BlockPSDTop.AIR_LEFT.data), false)
                .with(new Property<>(BlockPSDTop.AIR_RIGHT.data), false);
        world.setBlockState(topPos, topState, 3);
    }

    protected static final VoxelShape NORTH_SHAPE;
    protected static final VoxelShape SOUTH_SHAPE;
    protected static final VoxelShape EAST_SHAPE;
    protected static final VoxelShape WEST_SHAPE;

    public VoxelShape getOutlineShape2(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        Direction direction = IBlock.getStatePropertySafe(state, DirectionHelper.FACING);
        boolean bl = !isOpen(state);
        boolean bl2 = isRightHinge(state);
        switch (direction) {
            case WEST:
            default:
                return bl ? WEST_SHAPE : (bl2 ? SOUTH_SHAPE : NORTH_SHAPE);
            case NORTH:
                return bl ? NORTH_SHAPE : (bl2 ? WEST_SHAPE : EAST_SHAPE);
            case EAST:
                return bl ? EAST_SHAPE : (bl2 ? NORTH_SHAPE : SOUTH_SHAPE);
            case SOUTH:
                return bl ? SOUTH_SHAPE : (bl2 ? EAST_SHAPE : WEST_SHAPE);
        }
    }

    @Override
    public ActionResult onUse2(BlockState state, World world, BlockPos pos, PlayerEntity player, Hand hand, BlockHitResult hit) {
        if (world.isClient()) {
            return ActionResult.SUCCESS;
        }

        ItemStack handStack = player.getStackInHand(hand);
        Item handItem = handStack.getItem();

        if (handItem.data == CREATIVE_DRIVER_KEY.get().data || handItem.data == ADVANCED_DRIVER_KEY.get().data) {
            BlockState newState = cycleOpen(state);
            world.setBlockState(pos, newState, 10);

            if (isOpen(newState)) {
                player.sendMessage(Text.cast(TextHelper.translatable("tips.cabdoor.open")), true);
            } else {
                player.sendMessage(Text.cast(TextHelper.translatable("tips.cabdoor.close")), true);
            }
            return ActionResult.SUCCESS;
        }

        if (handItem.data == GUARD_KEY.get().data || handItem.data == BASIC_DRIVER_KEY.get().data) {
            player.sendMessage(Text.cast(TextHelper.translatable("tips.cabdoor.has.low")), true);
            return ActionResult.FAIL;
        }

        player.sendMessage(Text.cast(TextHelper.translatable("tips.cabdoor.has.nokey")), true);
        return ActionResult.FAIL;
    }

    public void addTooltips(ItemStack stack, @Nullable BlockView world, List<MutableText> tooltip, TooltipContext options) {
        tooltip.add(TranslationProvider.BLOCK_CAB_DOOR.getMutableText(new Object[0]).formatted(TextFormatting.GRAY));
    }

    static {
        NORTH_SHAPE = Block.createCuboidShape(0, 0, 0, 16, 16, 4);
        SOUTH_SHAPE = Block.createCuboidShape(0, 0, 12, 16, 16, 16);
        EAST_SHAPE = Block.createCuboidShape(12, 0, 0, 16, 16, 16);
        WEST_SHAPE = Block.createCuboidShape(0, 0, 0, 4, 16, 16);
    }
}
