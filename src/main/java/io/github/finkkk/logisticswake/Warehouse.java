package io.github.finkkk.logisticswake;

import com.simibubi.create.Create;
import com.simibubi.create.api.packager.InventoryIdentifier;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import com.simibubi.create.content.kinetics.belt.*;
import com.simibubi.create.content.kinetics.belt.behaviour.DirectBeltInputBehaviour;
import com.simibubi.create.content.kinetics.chainConveyor.ChainConveyorBlockEntity;
import com.simibubi.create.content.logistics.box.PackageItem;
import com.simibubi.create.content.logistics.packagePort.PackagePortTarget.ChainConveyorFrogportTarget;
import com.simibubi.create.content.logistics.packagePort.frogport.FrogportBlockEntity;
import com.simibubi.create.foundation.blockEntity.behaviour.BlockEntityBehaviour;
import com.simibubi.create.content.logistics.funnel.*;
import com.simibubi.create.content.logistics.packager.PackagerBlockEntity;
import com.simibubi.create.content.logistics.packager.IdentifiedInventory;
import com.simibubi.create.content.logistics.packager.PackagerItemHandler;
import com.simibubi.create.content.logistics.packagerLink.*;
import com.yision.phantom.block.phantomport.*;
import com.yision.phantom.logistics.courier.AirCourierLaunchRules;
import net.minecraft.core.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.*;
import java.util.*;
import java.util.stream.Stream;

final class Warehouse {
    static final String OUTSIDE = "起飞点或发货线路超出仓库唤醒范围，本次取货已取消";
    static final String MULTIPLE = "此频道的供货点分布超出单次唤醒范围，本次取货已取消";
    static final String INVALID = "仓库布局或动力已变化，请检查打包机、幻翼港口和起飞传送带";
    record Area(ResourceKey<Level> dimension, ChunkPos chunk, int side) {
        Area(ResourceKey<Level> dimension, ChunkPos chunk) { this(dimension, chunk, 1); }
        static Area at(GlobalPos pos) { return new Area(pos.dimension(), new ChunkPos(pos.pos())); }
        Area withSide(int side) { return new Area(dimension, chunk, side); }

        private int minX() { return chunk.x - (side - 1) / 2; }
        private int minZ() { return chunk.z - (side - 1) / 2; }

        Stream<ChunkPos> chunks() {
            return ChunkPos.rangeClosed(new ChunkPos(minX(), minZ()),
                new ChunkPos(minX() + side - 1, minZ() + side - 1));
        }

        boolean contains(ChunkPos pos) {
            return pos.x >= minX() && pos.x < minX() + side && pos.z >= minZ() && pos.z < minZ() + side;
        }

        BlockPos check(BlockPos pos) {
            if (!contains(new ChunkPos(pos))) throw new Refusal(OUTSIDE);
            return pos;
        }
    }

    record SupplyBounds(ResourceKey<Level> dimension, int minX, int minZ, int maxX, int maxZ) {
        Area anchor() {
            // The lower midpoint pairs with Area's east/south bias for even widths.
            return new Area(dimension, new ChunkPos(minX + (maxX - minX) / 2, minZ + (maxZ - minZ) / 2));
        }

        boolean fits(Area area) {
            return dimension.equals(area.dimension()) && area.contains(new ChunkPos(minX, minZ))
                && area.contains(new ChunkPos(maxX, maxZ));
        }
    }
    record Route(PackagerLinkBlockEntity link, PackagerBlockEntity machine, IdentifiedInventory inventory,
                 BlockPos input, BlockPos end) {}
    static final class Refusal extends RuntimeException {
        Refusal(String reason) { super(reason); }
    }

    static Set<GlobalPos> links(UUID network) {
        var data = Create.LOGISTICS.logisticsNetworks.get(network);
        return data == null ? Set.of() : data.totalLinks;
    }

    static SupplyBounds supplyBounds(Set<GlobalPos> links) {
        if (links.isEmpty()) throw new Refusal("发报机已选中频道，但机械动力找不到该频道的供货物流链接");
        var dimension = links.iterator().next().dimension();
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (GlobalPos link : links) {
            if (!link.dimension().equals(dimension)) throw new Refusal("此频道的供货点分布在不同维度，本次取货已取消");
            int x = SectionPos.blockToSectionCoord(link.pos().getX());
            int z = SectionPos.blockToSectionCoord(link.pos().getZ());
            minX = Math.min(minX, x);
            minZ = Math.min(minZ, z);
            maxX = Math.max(maxX, x);
            maxZ = Math.max(maxZ, z);
        }
        return new SupplyBounds(dimension, minX, minZ, maxX, maxZ);
    }

    static List<Route> inspectRoutes(ServerLevel level, Area area, Set<GlobalPos> links, UUID network, String address) {
        var routes = new ArrayList<Route>(links.size());
        for (GlobalPos link : links) {
            Route route = inspect(level, area, link.pos(), address);
            if (!route.link().behaviour.freqId.equals(network)) throw new Refusal(INVALID);
            routes.add(route);
        }
        return routes;
    }

    static Route inspect(ServerLevel level, Area area, BlockPos pos, String address) {
        area.check(pos);
        if (!(level.getBlockEntity(pos) instanceof PackagerLinkBlockEntity link))
            throw new Refusal("指定位置没有物流链接");
        BlockPos machine = area.check(pos.relative(PackagerLinkBlock.getConnectedDirection(link.getBlockState()).getOpposite()));
        PackagerBlockEntity packager = link.getPackager();
        if (packager == null) throw new Refusal("物流链接已禁用或没有连接打包机");
        BlockPos input = area.check(packager.targetInventory.getTarget().getOpposite().getPos());
        var inventory = packager.targetInventory.getIdentifiedInventory();
        if (inventory == null || inventory.handler() instanceof PackagerItemHandler)
            throw new Refusal("打包机没有可用的取货接口");
        checkInventoryBounds(area, inventory.identifier());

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
        if (level.getBlockEntity(machine.above()) instanceof FrogportBlockEntity sender
            && sender.target instanceof ChainConveyorFrogportTarget target) {
            if (port != null) throw new Refusal("打包机有多个可取货出口，无法确定发货线路");
            port = findChainOutlet(level, area, sender, target, address);
        }
        if (port == null) throw new Refusal("找不到发货线路，请检查打包机旁的幻翼港口或链式传送蛙港");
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
            checkPowerSource(level, area, part, visited);
        }
        var insertion = BlockEntityBehaviour.get(level, outlet.below(), DirectBeltInputBehaviour.TYPE);
        if (insertion == null || !insertion.canInsertFromSide(facing)
            || !AirCourierLaunchRules.canLaunchFrom(belt, entry.index, forward)) throw new Refusal(INVALID);
        return new Route(link, packager, inventory, input, end);
    }

    static void checkInventoryBounds(Area area, InventoryIdentifier identifier) {
        // Create exposes the whole footprint for multiblock vaults and double chests.
        if (identifier instanceof InventoryIdentifier.Bounds bounds) {
            var box = bounds.bounds();
            area.check(new BlockPos(box.minX(), box.minY(), box.minZ()));
            area.check(new BlockPos(box.maxX(), box.maxY(), box.maxZ()));
        } else if (identifier instanceof InventoryIdentifier.Pair pair) {
            area.check(pair.first());
            area.check(pair.second());
        }
    }

    private static BlockPos findChainOutlet(ServerLevel level, Area area, FrogportBlockEntity sender,
                                            ChainConveyorFrogportTarget target, String address) {
        BlockPos start = area.check(sender.getBlockPos().offset(target.relativePos));
        var pending = new ArrayDeque<BlockPos>();
        Set<BlockPos> visited = new HashSet<>();
        Set<BlockPos> power = new HashSet<>();
        Set<BlockPos> receivingFrogports = new HashSet<>();
        pending.add(start);
        while (!pending.isEmpty()) {
            BlockPos pos = area.check(pending.removeFirst());
            if (!visited.add(pos)) continue;
            if (!(level.getBlockEntity(pos) instanceof ChainConveyorBlockEntity chain) || chain.getSpeed() == 0)
                throw new Refusal("链式传送带尚未连接或没有动力");
            if (pos.equals(start) && target.connection != null && !chain.connections.contains(target.connection))
                throw new Refusal("打包机蛙港没有连接到有效的链式传送带");
            checkPowerSource(level, area, chain, power);
            for (BlockPos offset : chain.connections) {
                BlockPos peer = area.check(pos.offset(offset));
                if (!(level.getBlockEntity(peer) instanceof ChainConveyorBlockEntity next)
                    || !next.connections.contains(offset.multiply(-1))) throw new Refusal(INVALID);
                pending.addLast(peer);
            }
            collectFrogports(pos, chain.loopPorts, address, receivingFrogports);
            collectFrogports(pos, chain.travelPorts, address, receivingFrogports);
        }

        Set<BlockPos> flightPorts = new HashSet<>();
        for (BlockPos receiver : receivingFrogports) {
            area.check(receiver);
            if (level.getBlockEntity(receiver) instanceof FrogportBlockEntity
                && level.getBlockEntity(receiver.below()) instanceof PhantomPortBlockEntity) {
                flightPorts.add(receiver.below());
            } else if (address != null) {
                throw new Refusal("收货地址会匹配到未连接幻翼港口的蛙港，本次取货已取消");
            }
        }
        if (flightPorts.size() != 1)
            throw new Refusal("无法确定唯一的起飞港口，请检查链式传送带和接收蛙港的地址筛选");
        return flightPorts.iterator().next();
    }

    private static void collectFrogports(BlockPos chain, Map<BlockPos, ChainConveyorBlockEntity.ConnectedPort> ports,
                                         String address, Set<BlockPos> result) {
        ports.forEach((offset, port) -> {
            String filter = port.filter();
            if (filter != null && !filter.isBlank() && (address == null || PackageItem.matchAddress(address, filter)))
                result.add(chain.offset(offset));
        });
    }

    private static void checkPowerSource(ServerLevel level, Area area, KineticBlockEntity node, Set<BlockPos> visited) {
        while (node.source != null && visited.add(node.getBlockPos())) {
            if (!(level.getBlockEntity(area.check(node.source)) instanceof KineticBlockEntity source))
                throw new Refusal(INVALID);
            node = source;
        }
    }
}
