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
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.resources.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.*;
import net.minecraft.world.level.saveddata.SavedData;
import java.util.*;

final class Warehouse extends SavedData {
    static final String OUTSIDE = "起飞点或发货线路超出仓库区块，本次取货已取消";
    static final String INVALID = "仓库布局或动力已变化，请检查打包机、幻翼港口和起飞传送带";
    record Area(ResourceKey<Level> dimension, ChunkPos chunk) {
        static Area at(GlobalPos pos) { return new Area(pos.dimension(), new ChunkPos(pos.pos())); }
        BlockPos check(BlockPos pos) {
            if (!chunk.equals(new ChunkPos(pos))) throw new Refusal(OUTSIDE);
            return pos;
        }
    }
    record Route(UUID network, GlobalPos link, BlockPos packager, BlockPos input, BlockPos port, BlockPos end) {
        Area area() { return new Area(link.dimension(), new ChunkPos(input)); }
    }
    static final class Refusal extends RuntimeException {
        Refusal(String reason) { super(reason); }
    }

    private final Map<GlobalPos, Route> routes = new HashMap<>();
    private final Map<UUID, GlobalPos> primary = new HashMap<>();

    void register(Route r) {
        remove(r.link);
        routes.put(r.link, r);
        setDirty();
    }

    boolean remove(GlobalPos link) {
        if (routes.remove(link) == null) return false;
        primary.values().removeIf(link::equals);
        setDirty();
        return true;
    }

    void select(GlobalPos link) {
        Route r = routes.get(link);
        if (r == null) throw new Refusal("请先登记该物流链接");
        primary.put(r.network, link);
        setDirty();
    }

    List<Route> selected(UUID network) {
        var data = Create.LOGISTICS.logisticsNetworks.get(network);
        if (data == null) throw new Refusal("找不到物流网络");
        List<Route> valid = data.totalLinks.stream().map(routes::get)
            .filter(r -> r != null && r.network.equals(network)).toList();
        if (valid.isEmpty()) throw new Refusal("此频道没有已登记的仓库，请联系服主");
        Set<Area> areas = new HashSet<>();
        valid.forEach(r -> areas.add(r.area()));
        if (areas.size() == 1) return valid;
        GlobalPos main = primary.get(network);
        if (main == null || valid.stream().noneMatch(r -> r.link.equals(main)))
            throw new Refusal("此频道有多个仓库，请服主指定主仓");
        return valid.stream().filter(r -> r.area().equals(Area.at(main))).toList();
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
        return new Route(link.behaviour.freqId, location, machine, input, port, end);
    }

    @Override public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        ListTag list = new ListTag();
        for (Route r : routes.values()) {
            CompoundTag n = new CompoundTag();
            n.putUUID("Network", r.network);
            n.putString("Dimension", r.link.dimension().location().toString());
            n.putLong("Link", r.link.pos().asLong());
            n.putLong("Packager", r.packager.asLong());
            n.putLong("Input", r.input.asLong());
            n.putLong("Port", r.port.asLong());
            n.putLong("End", r.end.asLong());
            n.putBoolean("Primary", r.link.equals(primary.get(r.network)));
            list.add(n);
        }
        tag.put("Routes", list);
        return tag;
    }

    static Warehouse load(CompoundTag tag, HolderLookup.Provider registries) {
        Warehouse data = new Warehouse();
        for (Tag item : tag.getList("Routes", Tag.TAG_COMPOUND)) {
            CompoundTag n = (CompoundTag) item;
            var dim = ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(n.getString("Dimension")));
            var link = GlobalPos.of(dim, BlockPos.of(n.getLong("Link")));
            Route r = new Route(n.getUUID("Network"), link, BlockPos.of(n.getLong("Packager")),
                BlockPos.of(n.getLong("Input")), BlockPos.of(n.getLong("Port")), BlockPos.of(n.getLong("End")));
            data.routes.put(link, r);
            if (n.getBoolean("Primary")) data.primary.put(r.network, link);
        }
        return data;
    }
}
