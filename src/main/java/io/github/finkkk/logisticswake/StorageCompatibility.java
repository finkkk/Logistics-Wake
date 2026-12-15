package io.github.finkkk.logisticswake;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.github.finkkk.logisticswake.Warehouse.*;

final class StorageCompatibility {
    private static final String DRAWERS = "com.jaquadro.minecraft.storagedrawers.";
    private static final String SOPHISTICATED_CONTROLLER =
        "net.p3pp3rf1y.sophisticatedcore.controller.ControllerBlockEntityBase";

    static BlockPos discover(ServerLevel level, Footprint footprint, BlockPos target, BlockEntity entity,
                             boolean readInventory, Set<BlockPos> refreshedControllers) {
        if (entity == null) return null;
        String namespace = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()).getNamespace();
        try {
            if (namespace.equals("storagedrawers")) {
                return discoverDrawers(level, footprint, entity, readInventory, refreshedControllers);
            }
            if (namespace.equals("sophisticatedstorage") && isType(entity, SOPHISTICATED_CONTROLLER)) {
                var members = (List<?>) entity.getClass().getMethod("getStoragePositions").invoke(entity);
                var positions = members.stream().map(BlockPos.class::cast).toList();
                footprint.require(positions.stream().map(ChunkPos::new).toList());
                boolean missing = false;
                for (BlockPos pos : positions) {
                    try {
                        doubleChest(level, footprint, pos);
                    } catch (Loading e) {
                        missing = true;
                    }
                }
                if (missing) throw new Loading();
                return target;
            }
        } catch (ReflectiveOperationException | LinkageError failure) {
            com.mojang.logging.LogUtils.getLogger().warn("Could not discover storage at {}", target, failure);
            throw new Refusal("无法识别 " + namespace + " 的仓储范围，请检查服务端模组版本");
        }
        // A placed backpack and stand-alone containers expose their slots at the target.
        return null;
    }

    private static BlockPos discoverDrawers(ServerLevel level, Footprint footprint, BlockEntity target,
                                           boolean readInventory, Set<BlockPos> refreshedControllers)
        throws ReflectiveOperationException {
        String controllerType = DRAWERS + "block.tile.BlockEntityController";
        BlockEntity controller = target;
        if (isType(target, DRAWERS + "block.tile.BlockEntityControllerIO")) {
            var pos = (BlockPos) target.getClass().getMethod("getControllerPos").invoke(target);
            if (pos == null) throw new Refusal("抽屉控制器接口尚未绑定");
            controller = level.getBlockEntity(footprint.require(pos));
            if (controller == null || !isType(controller, controllerType)) throw new Refusal("找不到接口绑定的抽屉控制器");
        }
        if (!isType(controller, controllerType)) return null;

        BlockPos origin = controller.getBlockPos();
        if (refreshedControllers.contains(origin)) return origin;
        Class<?> networked = Class.forName(DRAWERS + "api.storage.INetworked");
        int range = drawerRange();
        var remote = controller.saveWithoutMetadata(level.registryAccess()).getList("RemoteNodes", Tag.TAG_COMPOUND);
        var next = new ArrayDeque<BlockPos>();
        for (int i = 0; i < remote.size(); i++) {
            var node = remote.getCompound(i);
            var pos = new BlockPos(node.getInt("x"), node.getInt("y"), node.getInt("z"));
            next.add(pos);
        }
        next.add(origin);

        var visited = new HashSet<BlockPos>();
        var boundController = networked.getMethod("getBoundControlGroup");
        boolean missing = false;
        while (!next.isEmpty()) {
            BlockPos pos = next.removeFirst();
            if (!visited.add(pos) || level.isOutsideBuildHeight(pos)) continue;
            // Persisted remote nodes must be readable before the controller validates its bindings.
            if (!footprint.probe(pos)) {
                missing = true;
                continue;
            }
            var block = level.getBlockState(pos).getBlock();
            if (!networked.isInstance(block)) continue;
            Object bound = boundController.invoke(block);
            if (bound != null && bound != controller) continue;
            for (Direction direction : Direction.values()) {
                BlockPos neighbor = pos.relative(direction);
                if (Math.abs(neighbor.getX() - origin.getX()) <= range
                    && Math.abs(neighbor.getY() - origin.getY()) <= range
                    && Math.abs(neighbor.getZ() - origin.getZ()) <= range) next.add(neighbor);
            }
        }
        if (missing) throw new Loading();
        if (readInventory) controller.getClass().getMethod("updateCache").invoke(controller);
        refreshedControllers.add(origin);
        return origin;
    }

    private static int drawerRange() throws ReflectiveOperationException {
        var configClass = Class.forName(DRAWERS + "config.ModCommonConfig");
        var config = configClass.getField("INSTANCE").get(null);
        var controller = configClass.getField("CONTROLLER").get(config);
        var range = controller.getClass().getField("controllerRange");
        return (int) range.getType().getMethod("get").invoke(range.get(controller));
    }

    private static boolean isType(BlockEntity entity, String name) {
        for (Class<?> type = entity.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().equals(name)) return true;
        }
        return false;
    }
}
