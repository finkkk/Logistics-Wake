package io.github.finkkk.logisticswake;

import com.simibubi.create.Create;
import com.simibubi.create.api.packager.InventoryIdentifier;
import com.simibubi.create.content.logistics.packager.PackagerBlockEntity;
import com.simibubi.create.content.logistics.packager.IdentifiedInventory;
import com.simibubi.create.content.logistics.packager.PackagerItemHandler;
import com.simibubi.create.content.logistics.packagerLink.*;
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

/** 从物流链接定位打包机和真实容器，并记录读取库存所必需的区块。整个过程只做只读探测。 */
final class Warehouse {
    record Area(ResourceKey<Level> dimension, UUID network) {}

    /** 唤醒按「维度 + 物流频道」区分；同一频道的供货点必须位于同一维度。 */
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

    /** 一次探测涉及的全部区块：不管当前是否可读都会记录，供上层申请查看票据。 */
    static final class Footprint {
        final Set<ChunkPos> chunks = new LinkedHashSet<>();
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

    /**
     * 读取频道供货点对应的打包机、目标容器及其占用的区块。
     * 任何必需区块不可读都抛 {@link Loading}，让上层保留已收集的区块并在加载完成后重试。
     */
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

}
