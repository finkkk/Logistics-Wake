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
import com.simibubi.create.infrastructure.config.AllConfigs;
import com.yision.phantom.block.phantomport.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import com.simibubi.create.content.logistics.vault.ItemVaultBlock;
import com.simibubi.create.content.logistics.vault.ItemVaultBlockEntity;
import java.util.*;
import java.util.function.Predicate;

final class Warehouse {
    record Area(ResourceKey<Level> dimension, UUID network) {}

    static Area areaFor(UUID network, Set<GlobalPos> links) {
        if (links.isEmpty()) throw new Refusal("机械动力找不到该频道的供货物流链接");
        var dimension = links.iterator().next().dimension();
        for (GlobalPos link : links) {
            if (!link.dimension().equals(dimension)) throw new Refusal("此频道的供货点分布在不同维度");
        }
        return new Area(dimension, network);
    }

    record Supply(PackagerLinkBlockEntity link, PackagerBlockEntity machine, IdentifiedInventory inventory, BlockPos storage) {}

    static final class Refusal extends RuntimeException {
        Refusal(String reason) { super(reason); }
    }

    static final class Loading extends RuntimeException {
        Loading() { super(null, null, false, false); }
    }

    static final class Footprint {
        final Set<ChunkPos> chunks = new LinkedHashSet<>();
        final Set<ChunkPos> working = new LinkedHashSet<>();
        final Set<BlockPos> dropFunnels = new HashSet<>();
        private final Predicate<ChunkPos> readable;

        Footprint(Predicate<ChunkPos> readable) {
            this.readable = readable;
        }

        boolean probe(BlockPos pos) {
            var chunk = new ChunkPos(pos);
            chunks.add(chunk);
            return readable.test(chunk);
        }

        BlockPos require(BlockPos pos) {
            if (!probe(pos)) throw new Loading();
            return pos;
        }

        BlockPos work(BlockPos pos) {
            require(pos);
            working.add(new ChunkPos(pos));
            return pos;
        }

        void require(Collection<ChunkPos> positions) {
            chunks.addAll(positions);
            if (!positions.stream().allMatch(readable)) throw new Loading();
        }

        void box(BlockPos min, BlockPos max) {
            require(chunkRange(new ChunkPos(min), new ChunkPos(max)));
        }
    }

    private static List<ChunkPos> chunkRange(ChunkPos first, ChunkPos last) {
        long count = (last.x - first.x + 1L) * (last.z - first.z + 1L);
        if (count > 1024) throw new Refusal("仓库至少需要 " + count + " 个区块，超出支持的最大范围");
        return ChunkPos.rangeClosed(first, last).toList();
    }

    static Set<GlobalPos> links(UUID network) {
        if (network == null) return Set.of();
        var data = Create.LOGISTICS.logisticsNetworks.get(network);
        return data == null ? Set.of() : data.totalLinks;
    }

    static Set<ChunkPos> linkChunks(Set<GlobalPos> links) {
        var chunks = new LinkedHashSet<ChunkPos>();
        for (GlobalPos link : links) chunks.add(new ChunkPos(link.pos()));
        return chunks;
    }

    static List<Supply> supplies(ServerLevel level, Footprint footprint, Set<GlobalPos> links, UUID network,
                                 boolean readInventory) {
        footprint.require(linkChunks(links));
        var suppliers = new ArrayList<Supply>(links.size());
        var refreshedControllers = new HashSet<BlockPos>();
        boolean missing = false;
        for (GlobalPos location : links) {
            try {
                BlockPos pos = location.pos();
                if (!(level.getBlockEntity(pos) instanceof PackagerLinkBlockEntity link)
                    || !network.equals(link.behaviour.freqId) || link.behaviour.redstonePower == 15) continue;
                Direction side = PackagerLinkBlock.getConnectedDirection(link.getBlockState());
                BlockPos machine = footprint.require(pos.relative(side.getOpposite()));
                if (!(level.getBlockEntity(machine) instanceof PackagerBlockEntity packager)) {
                    if (readInventory) throw new Refusal("物流链接 " + pos.toShortString() + " 未连接打包机");
                    continue;
                }
                BlockPos target = footprint.require(packager.targetInventory.getTarget().getOpposite().getPos());
                BlockPos source = findStorage(level, footprint, target, readInventory, refreshedControllers);
                if (!readInventory) continue;
                packager.targetInventory.findNewCapability();
                var inventory = packager.targetInventory.getIdentifiedInventory();
                if (inventory == null) throw new Refusal("打包机无法读取 " + target.toShortString() + " 处的容器");
                if (inventory.handler() instanceof PackagerItemHandler) continue;
                if (!(level.getBlockEntity(target) instanceof ItemVaultBlockEntity)) {
                    switch (inventory.identifier()) {
                        case InventoryIdentifier.Bounds bounds -> {
                            var box = bounds.bounds();
                            footprint.box(new BlockPos(box.minX(), box.minY(), box.minZ()),
                                new BlockPos(box.maxX(), box.maxY(), box.maxZ()));
                        }
                        case InventoryIdentifier.Pair pair -> footprint.require(List.of(new ChunkPos(pair.first()), new ChunkPos(pair.second())));
                        case null, default -> {}
                    }
                }
                suppliers.add(new Supply(link, packager, inventory, source));
            } catch (Loading e) {
                missing = true;
            }
        }
        if (missing) throw new Loading();
        return suppliers;
    }

    private static BlockPos findStorage(ServerLevel level, Footprint footprint, BlockPos pos, boolean readInventory,
                                        Set<BlockPos> refreshedControllers) {
        var chest = doubleChest(level, footprint, pos);
        if (chest != null) return chest;
        var entity = level.getBlockEntity(pos);
        if (entity instanceof ItemVaultBlockEntity part) {
            BlockPos origin = footprint.require(part.getController());
            if (!(level.getBlockEntity(origin) instanceof ItemVaultBlockEntity controller) || !controller.isController())
                throw new Refusal("物品保险库的控制器不可用，无法确认完整库存");
            int width = controller.getWidth() - 1;
            int length = controller.getHeight() - 1;
            if (width < 0 || length < 0) throw new Refusal("物品保险库尚未成形，无法确认完整库存");
            boolean alongZ = ItemVaultBlock.getVaultBlockAxis(controller.getBlockState()) == Direction.Axis.Z;
            var end = alongZ ? origin.offset(width, width, length) : origin.offset(length, width, width);
            footprint.box(origin, end);
            for (BlockPos member : BlockPos.betweenClosed(origin, end)) {
                if (!(level.getBlockEntity(member) instanceof ItemVaultBlockEntity vault)
                    || !origin.equals(vault.getController())) {
                    throw new Refusal("物品保险库缺少组成方块，无法确认完整库存");
                }
            }
            return origin;
        }
        return StorageCompatibility.discover(level, footprint, pos, entity, readInventory, refreshedControllers);
    }

    static BlockPos doubleChest(ServerLevel level, Footprint footprint, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        boolean knownChest = state.getBlock() instanceof ChestBlock
            || BuiltInRegistries.BLOCK.getKey(state.getBlock()).getNamespace().equals("sophisticatedstorage");
        if (!knownChest || !state.hasProperty(ChestBlock.TYPE) || !state.hasProperty(ChestBlock.FACING)
            || state.getValue(ChestBlock.TYPE) == ChestType.SINGLE) return null;

        var other = footprint.require(pos.relative(ChestBlock.getConnectedDirection(state)));
        var otherState = level.getBlockState(other);
        if (!otherState.is(state.getBlock()) || otherState.getValue(ChestBlock.TYPE) != state.getValue(ChestBlock.TYPE).getOpposite()
            || !other.relative(ChestBlock.getConnectedDirection(otherState)).equals(pos)
            || otherState.getValue(ChestBlock.FACING) != state.getValue(ChestBlock.FACING))
            throw new Refusal("双箱 " + pos.toShortString() + " 缺少另一半，无法确认完整库存");
        return pos.compareTo(other) > 0 ? other : pos;
    }

    static void findDispatchChunks(ServerLevel level, Footprint footprint, BlockPos machine, String address) {
        // Only enforce spatial limits on known infrastructure. Equipment failures are handled by the native transport.
        footprint.work(machine);
        Set<BlockPos> power = new HashSet<>();
        Set<BlockPos> belts = new HashSet<>();
        for (Direction side : Direction.values()) {
            BlockPos adjacent = machine.relative(side);
            footprint.require(adjacent);
            if (level.getBlockEntity(adjacent) instanceof PhantomPortBlockEntity p
                && p.getBlockState().getValue(PhantomPortBlock.FACING) != side.getOpposite()) {
                checkLaunchBelt(level, footprint, p, belts, power);
            }
        }
        if (level.getBlockEntity(machine.above()) instanceof FrogportBlockEntity sender
            && sender.target instanceof ChainConveyorFrogportTarget target) {
            footprint.work(sender.getBlockPos());
            checkChainBounds(level, footprint, sender, target, address, belts, power);
        }
    }

    private static void checkLaunchBelt(ServerLevel level, Footprint footprint, PhantomPortBlockEntity port,
                                         Set<BlockPos> belts, Set<BlockPos> power) {
        Direction facing = port.getBlockState().getValue(PhantomPortBlock.FACING);
        BlockPos outlet = footprint.work(port.getBlockPos()).relative(facing);
        footprint.require(outlet);
        var funnel = level.getBlockState(outlet);
        boolean correct = com.simibubi.create.AllBlocks.ANDESITE_FUNNEL.has(funnel)
            && funnel.getValue(FunnelBlock.FACING) == facing && funnel.getValue(FunnelBlock.EXTRACTING)
            || com.simibubi.create.AllBlocks.ANDESITE_BELT_FUNNEL.has(funnel)
            && funnel.getValue(BeltFunnelBlock.HORIZONTAL_FACING) == facing
            && funnel.getValue(BeltFunnelBlock.SHAPE) != BeltFunnelBlock.Shape.PULLING;
        if (!correct) return;
        footprint.work(outlet);
        if (!(level.getBlockEntity(footprint.require(outlet.below())) instanceof BeltBlockEntity entry)) return;
        if (com.simibubi.create.AllBlocks.ANDESITE_FUNNEL.has(funnel)) footprint.dropFunnels.add(outlet);
        if (!belts.add(footprint.work(entry.getController()))) return;
        BeltBlockEntity belt = entry.getControllerBE();
        if (belt == null || belt.beltLength <= 0) return;
        for (int i = 0; i < belt.beltLength; i++) {
            var segment = footprint.work(BeltHelper.getPositionForOffset(belt, i));
            if (level.getBlockEntity(segment) instanceof BeltBlockEntity part && part.getController().equals(belt.getBlockPos()))
                checkPowerSource(level, footprint, part, power);
        }
    }

    private static void checkChainBounds(ServerLevel level, Footprint footprint, FrogportBlockEntity sender,
                                          ChainConveyorFrogportTarget target, String address,
                                          Set<BlockPos> belts, Set<BlockPos> power) {
        BlockPos start = footprint.work(sender.getBlockPos().offset(target.relativePos));
        var pending = new ArrayDeque<BlockPos>();
        Set<BlockPos> visited = new HashSet<>();
        Set<BlockPos> receivingFrogports = new HashSet<>();
        Map<BlockPos, ChainConveyorBlockEntity> conveyors = new HashMap<>();
        Set<ChunkPos> search = new HashSet<>();
        // Placement permits the configured range plus two blocks. Leave room for the chain's offset from its anchors.
        int range = AllConfigs.server().logistics.packagePortRange.get() + 4;
        pending.add(start);
        while (!pending.isEmpty()) {
            BlockPos pos = footprint.work(pending.removeFirst());
            if (!visited.add(pos)) continue;
            if (!(level.getBlockEntity(pos) instanceof ChainConveyorBlockEntity chain)) continue;
            conveyors.put(pos, chain);
            addFrogportSearchChunks(search, pos, pos, range);
            checkPowerSource(level, footprint, chain, power);
            for (BlockPos offset : chain.connections) {
                BlockPos peer = footprint.work(pos.offset(offset));
                if (level.getBlockEntity(peer) instanceof ChainConveyorBlockEntity next
                    && next.connections.contains(offset.multiply(-1))) {
                    addFrogportSearchChunks(search, pos, peer, range);
                    pending.addLast(peer);
                }
            }
            collectFrogports(pos, chain.loopPorts, address, receivingFrogports);
            collectFrogports(pos, chain.travelPorts, address, receivingFrogports);
        }

        // Create rebuilds the live port maps in frogport ticks. During read-only discovery,
        // use each frogport's persisted target so its chunk can be promoted even after a cold load.
        footprint.require(search);
        for (ChunkPos pos : search) {
            var chunk = level.getChunkSource().getChunkNow(pos.x, pos.z);
            if (chunk == null) throw new Loading();
            for (var entity : chunk.getBlockEntities().values()) {
                if (!(entity instanceof FrogportBlockEntity frog) || !(frog.target instanceof ChainConveyorFrogportTarget receiver))
                    continue;
                var chain = conveyors.get(frog.getBlockPos().offset(receiver.relativePos));
                if (chain == null || (receiver.connection != null && !chain.connections.contains(receiver.connection))) continue;
                String filter = frog.getFilterString();
                if (filter != null && !filter.isBlank() && PackageItem.matchAddress(address, filter))
                    receivingFrogports.add(frog.getBlockPos());
            }
        }
        for (BlockPos receiver : receivingFrogports) {
            footprint.work(receiver);
            if (level.getBlockEntity(receiver) instanceof FrogportBlockEntity
                && level.getBlockEntity(receiver.below()) instanceof PhantomPortBlockEntity port) {
                checkLaunchBelt(level, footprint, port, belts, power);
            }
        }
    }

    private static void addFrogportSearchChunks(Set<ChunkPos> chunks, BlockPos first, BlockPos second, int range) {
        var min = new BlockPos(Math.min(first.getX(), second.getX()) - range, 0, Math.min(first.getZ(), second.getZ()) - range);
        var max = new BlockPos(Math.max(first.getX(), second.getX()) + range, 0, Math.max(first.getZ(), second.getZ()) + range);
        chunks.addAll(chunkRange(new ChunkPos(min), new ChunkPos(max)));
    }

    private static void collectFrogports(BlockPos chain, Map<BlockPos, ChainConveyorBlockEntity.ConnectedPort> ports,
                                         String address, Set<BlockPos> result) {
        ports.forEach((offset, port) -> {
            String filter = port.filter();
            if (filter != null && !filter.isBlank() && PackageItem.matchAddress(address, filter))
                result.add(chain.offset(offset));
        });
    }

    private static void checkPowerSource(ServerLevel level, Footprint footprint, KineticBlockEntity node, Set<BlockPos> visited) {
        while (node.source != null && visited.add(node.getBlockPos())) {
            if (!(level.getBlockEntity(footprint.work(node.source)) instanceof KineticBlockEntity source)) break;
            node = source;
        }
    }
}
