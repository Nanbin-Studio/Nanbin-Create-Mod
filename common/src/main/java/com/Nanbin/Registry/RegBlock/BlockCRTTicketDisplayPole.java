package com.Nanbin.Registry.RegBlock;

import com.Nanbin.mapping.BlockExtension;
import com.Nanbin.mapping.DirectionHelper;
import net.minecraft.block.AbstractBlock;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.property.Properties;
import net.minecraft.state.property.Property;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.BlockView;
import org.mtr.block.IBlock;

import java.util.List;

/**
 * CRT 闸机状态显示器立柱：细立柱方块，只有水平朝向属性，无方块实体。
 */
public class BlockCRTTicketDisplayPole extends BlockExtension implements DirectionHelper {

	public BlockCRTTicketDisplayPole(AbstractBlock.Settings settings) {
		super(settings);
	}

	@Override
	public BlockState getPlacementState2(ItemPlacementContext ctx) {
		return getDefaultState2().with(FACING, ctx.getHorizontalPlayerFacing());
	}

	@Override
	public VoxelShape getOutlineShape2(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
		return IBlock.getVoxelShapeByDirection(7, 0, 7, 9, 16, 9, IBlock.getStatePropertySafe(state, FACING));
	}

	@Override
	public VoxelShape getCollisionShape2(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
		return IBlock.getVoxelShapeByDirection(7, 0, 7, 9, 16, 9, IBlock.getStatePropertySafe(state, FACING));
	}

	@Override
	public void addBlockProperties(List<Property<?>> properties) {
		super.addBlockProperties(properties);
		properties.add(Properties.HORIZONTAL_FACING);
	}
}
