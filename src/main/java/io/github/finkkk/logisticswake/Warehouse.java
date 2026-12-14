package io.github.finkkk.logisticswake;

import com.simibubi.create.Create;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import com.simibubi.create.content.kinetics.belt.*;
import com.simibubi.create.content.kinetics.belt.behaviour.DirectBeltInputBehaviour;
import com.simibubi.create.foundation.blockEntity.behaviour.BlockEntityBehaviour;
import com.simibubi.create.content.logistics.funnel.*;
import com.simibubi.create.content.logistics.packager.PackagerBlockEntity;
import com.simibubi.create.content.logistics.packagerLink.*;
import com.yision.phantom.block.phantomport.*;
import com.yision.phantom.logistics.courier.AirCourierLaunchRules;
import net.minecraft.core.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.*;
import java.util.*;

final class Warehouse {
    static final String OUTSIDE = "起飞点或发货线路超出仓库区块，本次取货已取消";
    static final String MULTIPLE = "此频道绑定了多个仓库，无法临时加载，本次取货已取消";
    static final String INVALID = "仓库布局或动力已变化，请检查打包机、幻翼港口和起飞传送带";
    record Area(ResourceKey<Level> dimension, ChunkPos chunk) {
        static Area at(GlobalPos pos) { return new Area(pos.dimension(), new ChunkPos(pos.pos())); }
        BlockPos check(BlockPos pos) {
            if (!chunk.equals(new ChunkPos(pos))) throw new Refusal(OUTSIDE);
            return pos;
        }
    }
    record Route(UUID network, GlobalPos link, BlockPos input, BlockPos end) {}
    static final class Refusal extends RuntimeException {
        Refusal(String reason) { super(reason); }
    }

    static Set<GlobalPos> links(UUID network) {
        var data = Create.LOGISTICS.logisticsNetworks.get(network);
        return data == null ? Set.of() : data.totalLinks;
    }

    static Area singleArea(Set<GlobalPos> links) {
        if (links.isEmpty()) throw new Refusal("此频道没有供货物流链接");
        Area area = Area.at(links.iterator().next());
        if (links.stream().anyMatch(pos -> !Area.at(pos).equals(area))) throw new Refusal(MULTIPLE);
        return area;
    }

    static List<Route> inspectRoutes(ServerLevel level, Set<GlobalPos> links, UUID network) {
        var routes = new ArrayList<Route>(links.size());
        for (GlobalPos link : links) {
            Route route = inspect(level, link.pos());
            if (!route.network().equals(network)) throw new Refusal(INVALID);
            routes.add(route);
        }
        return routes;
    }

    static Route inspect(ServerLevel level, BlockPos pos) {
        var location = GlobalPos.of(level.dimension(), pos);
        var area = Area.at(location);
        if (!(level.getBlockEntity(pos) instanceof PackagerLinkBlockEntity link))
            throw new Refusal("指定位置没有物流链接");
        BlockPos machine = area.check(pos.relative(PackagerLinkBlock.getConnectedDirection(link.getBlockState()).getOpposite()));
        PackagerBlockEntity packager = link.getPackager();
        if (packager == null) throw new Refusal("物流链接已禁用或没有连接打包机");
        BlockPos input = area.check(packager.targetInventory.getTarget().getOpposite().getPos());
        if (!packager.targetInventory.hasInventory()) throw new Refusal("打包机没有可用的取货接口");

        BlockPos port = null;
        for (Direction side : Direction.values()) {
            BlockPos adjacent = machine.relative(side);
            if (!level.hasChunkAt(adjacent)) continue;
            if (level.getBlockEntity(adjacent) instanceof PhantomPortBlockEntity p
                && p.getBlockState().getValue(PhantomPortBlock.FACING) != side.getOpposite()) {
                if (port != null) throw new Refusal("打包机旁有多个可取货港口，无法确定发货线路");
                port = area.check(adjacent);
            }
        }
        if (port == null) throw new Refusal("打包机必须与幻翼港口直接相邻");
        Direction facing = level.getBlockState(port).getValue(PhantomPortBlock.FACING);
        BlockPos outlet = area.check(port.relative(facing));
        var funnel = level.getBlockState(outlet);
        boolean correct = com.simibubi.create.AllBlocks.ANDESITE_FUNNEL.has(funnel)
            && funnel.getValue(FunnelBlock.FACING) == facing && funnel.getValue(FunnelBlock.EXTRACTING)
            || com.simibubi.create.AllBlocks.ANDESITE_BELT_FUNNEL.has(funnel)
            && funnel.getValue(BeltFunnelBlock.HORIZONTAL_FACING) == facing
            && funnel.getValue(BeltFunnelBlock.SHAPE) != BeltFunnelBlock.Shape.PULLING;
        if (!correct || !(level.getBlockEntity(outlet.below()) instanceof BeltBlockEntity entry))
            throw new Refusal("港口正面需要安山漏斗和起飞传送带");
        area.check(entry.getController());
        BeltBlockEntity belt = entry.getControllerBE();
        if (belt == null || belt.beltLength <= 0) throw new Refusal(INVALID);
        boolean forward = belt.getDirectionAwareBeltMovementSpeed() > 0;
        BlockPos end = area.check(BeltHelper.getPositionForOffset(belt, forward ? belt.beltLength - 1 : 0));
        Set<BlockPos> visited = new HashSet<>();
        for (int i = 0; i < belt.beltLength; i++) {
            var segment = area.check(BeltHelper.getPositionForOffset(belt, i));
            if (!(level.getBlockEntity(segment) instanceof BeltBlockEntity part)
                || !part.getController().equals(belt.getBlockPos()) || part.index != i) throw new Refusal(INVALID);
            KineticBlockEntity node = part;
            while (node.source != null && visited.add(node.getBlockPos())) {
                if (!(level.getBlockEntity(area.check(node.source)) instanceof KineticBlockEntity source))
                    throw new Refusal(INVALID);
                node = source;
            }
        }
        var insertion = BlockEntityBehaviour.get(level, outlet.below(), DirectBeltInputBehaviour.TYPE);
        if (insertion == null || !insertion.canInsertFromSide(facing)
            || !AirCourierLaunchRules.canLaunchFrom(belt, entry.index, forward)) throw new Refusal(INVALID);
        return new Route(link.behaviour.freqId, location, input, end);
    }
}
