package io.github.finkkk.logisticswake;

import com.simibubi.create.Create;
import com.simibubi.create.api.packager.InventoryIdentifier;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import com.simibubi.create.content.kinetics.belt.*;
import com.simibubi.create.content.kinetics.chainConveyor.ChainConveyorBlockEntity;
import com.simibubi.create.content.logistics.box.PackageItem;
import com.simibubi.create.content.logistics.packagePort.PackagePortTarget.ChainConveyorFrogportTarget;
import com.simibubi.create.content.logistics.packagePort.frogport.FrogportBlockEntity;
import com.simibubi.create.content.logistics.funnel.*;
import com.simibubi.create.content.logistics.packager.PackagerBlockEntity;
import com.simibubi.create.content.logistics.packager.IdentifiedInventory;
import com.simibubi.create.content.logistics.packager.PackagerItemHandler;
import com.simibubi.create.content.logistics.packagerLink.*;
import com.yision.phantom.block.phantomport.*;
import net.minecraft.core.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.*;
import java.util.*;
import java.util.stream.Stream;

final class Warehouse {
    static final String OUTSIDE = "起飞点或发货线路超出仓库唤醒范围，本次取货已取消";
    static final String MULTIPLE = "此频道的供货点分布超出单次唤醒范围，本次取货已取消";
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
            if (!contains(new ChunkPos(pos))) throw new OutsideArea();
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
    record Supply(PackagerLinkBlockEntity link, PackagerBlockEntity machine, IdentifiedInventory inventory) {}
    static class Refusal extends RuntimeException {
        Refusal(String reason) { super(reason); }
    }

    private static final class OutsideArea extends Refusal {
        OutsideArea() { super(OUTSIDE); }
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

    static List<Supply> supplies(ServerLevel level, Area area, Set<GlobalPos> links, UUID network, boolean ordering) {
        var supplies = new ArrayList<Supply>(links.size());
        for (GlobalPos location : links) {
            BlockPos pos = location.pos();
            if (!(level.getBlockEntity(pos) instanceof PackagerLinkBlockEntity link)
                || !network.equals(link.behaviour.freqId) || link.behaviour.redstonePower == 15) continue;
            try {
                area.check(pos);
                area.check(pos.relative(PackagerLinkBlock.getConnectedDirection(link.getBlockState()).getOpposite()));
                PackagerBlockEntity packager = link.getPackager();
                if (packager == null) continue;
                area.check(packager.targetInventory.getTarget().getOpposite().getPos());
                var inventory = packager.targetInventory.getIdentifiedInventory();
                if (inventory == null || inventory.handler() instanceof PackagerItemHandler) continue;
                checkInventoryBounds(area, inventory.identifier());
                supplies.add(new Supply(link, packager, inventory));
            } catch (OutsideArea e) {
                // The terminal can still show stock from other suppliers inside this wake area.
                if (ordering) throw e;
            }
        }
        return supplies;
    }

    static void checkDispatchBounds(ServerLevel level, Area area, BlockPos machine, String address) {
        // Only enforce spatial limits on known infrastructure. Equipment failures are handled by the native transport.
        Set<BlockPos> power = new HashSet<>();
        Set<BlockPos> belts = new HashSet<>();
        for (Direction side : Direction.values()) {
            BlockPos adjacent = machine.relative(side);
            if (!level.hasChunkAt(adjacent)) continue;
            if (level.getBlockEntity(adjacent) instanceof PhantomPortBlockEntity p
                && p.getBlockState().getValue(PhantomPortBlock.FACING) != side.getOpposite()) {
                checkLaunchBelt(level, area, p, belts, power);
            }
        }
        if (level.getBlockEntity(machine.above()) instanceof FrogportBlockEntity sender
            && sender.target instanceof ChainConveyorFrogportTarget target) {
            checkChainBounds(level, area, sender, target, address, belts, power);
        }
    }

    private static void checkLaunchBelt(ServerLevel level, Area area, PhantomPortBlockEntity port,
                                         Set<BlockPos> belts, Set<BlockPos> power) {
        Direction facing = port.getBlockState().getValue(PhantomPortBlock.FACING);
        BlockPos outlet = area.check(port.getBlockPos()).relative(facing);
        if (!level.hasChunkAt(outlet)) return;
        var funnel = level.getBlockState(outlet);
        boolean correct = com.simibubi.create.AllBlocks.ANDESITE_FUNNEL.has(funnel)
            && funnel.getValue(FunnelBlock.FACING) == facing && funnel.getValue(FunnelBlock.EXTRACTING)
            || com.simibubi.create.AllBlocks.ANDESITE_BELT_FUNNEL.has(funnel)
            && funnel.getValue(BeltFunnelBlock.HORIZONTAL_FACING) == facing
            && funnel.getValue(BeltFunnelBlock.SHAPE) != BeltFunnelBlock.Shape.PULLING;
        if (!correct) return;
        area.check(outlet);
        if (!(level.getBlockEntity(outlet.below()) instanceof BeltBlockEntity entry)) return;
        if (!belts.add(area.check(entry.getController()))) return;
        BeltBlockEntity belt = entry.getControllerBE();
        if (belt == null || belt.beltLength <= 0) return;
        for (int i = 0; i < belt.beltLength; i++) {
            var segment = area.check(BeltHelper.getPositionForOffset(belt, i));
            if (level.getBlockEntity(segment) instanceof BeltBlockEntity part && part.getController().equals(belt.getBlockPos()))
                checkPowerSource(level, area, part, power);
        }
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

    private static void checkChainBounds(ServerLevel level, Area area, FrogportBlockEntity sender,
                                          ChainConveyorFrogportTarget target, String address,
                                          Set<BlockPos> belts, Set<BlockPos> power) {
        BlockPos start = area.check(sender.getBlockPos().offset(target.relativePos));
        var pending = new ArrayDeque<BlockPos>();
        Set<BlockPos> visited = new HashSet<>();
        Set<BlockPos> receivingFrogports = new HashSet<>();
        pending.add(start);
        while (!pending.isEmpty()) {
            BlockPos pos = area.check(pending.removeFirst());
            if (!visited.add(pos)) continue;
            if (!(level.getBlockEntity(pos) instanceof ChainConveyorBlockEntity chain)) continue;
            checkPowerSource(level, area, chain, power);
            for (BlockPos offset : chain.connections) {
                BlockPos peer = area.check(pos.offset(offset));
                if (level.getBlockEntity(peer) instanceof ChainConveyorBlockEntity next
                    && next.connections.contains(offset.multiply(-1))) pending.addLast(peer);
            }
            collectFrogports(pos, chain.loopPorts, address, receivingFrogports);
            collectFrogports(pos, chain.travelPorts, address, receivingFrogports);
        }

        for (BlockPos receiver : receivingFrogports) {
            area.check(receiver);
            if (level.getBlockEntity(receiver) instanceof FrogportBlockEntity
                && level.getBlockEntity(receiver.below()) instanceof PhantomPortBlockEntity port) {
                checkLaunchBelt(level, area, port, belts, power);
            }
        }
    }

    private static void collectFrogports(BlockPos chain, Map<BlockPos, ChainConveyorBlockEntity.ConnectedPort> ports,
                                         String address, Set<BlockPos> result) {
        ports.forEach((offset, port) -> {
            String filter = port.filter();
            if (filter != null && !filter.isBlank() && PackageItem.matchAddress(address, filter))
                result.add(chain.offset(offset));
        });
    }

    private static void checkPowerSource(ServerLevel level, Area area, KineticBlockEntity node, Set<BlockPos> visited) {
        while (node.source != null && visited.add(node.getBlockPos())) {
            if (!(level.getBlockEntity(area.check(node.source)) instanceof KineticBlockEntity source)) break;
            node = source;
        }
    }
}
