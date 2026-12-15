package io.github.finkkk.logisticswake;

import com.google.common.collect.LinkedListMultimap;
import com.simibubi.create.content.logistics.box.PackageItem;
import com.simibubi.create.content.logistics.crate.BottomlessItemHandler;
import com.simibubi.create.content.logistics.packager.*;
import com.simibubi.create.content.logistics.packagerLink.*;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import com.yision.phantom.logistics.address.PhantomAddressRules;
import com.yision.phantom.logistics.courier.AirCourierDimensionRules;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import org.apache.commons.lang3.mutable.MutableBoolean;
import java.util.*;
import static io.github.finkkk.logisticswake.Warehouse.*;

final class Orders {
    static final String SHORT = "一次只能加载一个仓库，当前仓库库存不足";
    private record Source(PackagerBlockEntity machine, InventorySummary available) {}
    private final List<Source> sources = new ArrayList<>();
    final InventorySummary stock = new InventorySummary();

    Orders(List<Supply> suppliers) {
        suppliers.sort(Comparator.comparingInt(supply -> supply.link().behaviour.redstonePower));
        List<IdentifiedInventory> seen = new ArrayList<>();
        Set<BlockPos> storages = new HashSet<>();
        for (Supply supply : suppliers) {
            var machine = supply.machine();
            if (seen.stream().anyMatch(machine::isTargetingSameInventory)) continue;
            if (supply.storage() != null && !storages.add(supply.storage())) continue;
            var inventory = supply.inventory();
            seen.add(inventory);
            var handler = inventory.handler();
            InventorySummary available = new InventorySummary();
            // Reading stock must not invoke any extraction path.
            if (handler instanceof BottomlessItemHandler) {
                available.add(handler.getStackInSlot(0).copy(), 1_000_000_000);
            } else {
                for (int slot = 0; slot < handler.getSlots(); slot++) {
                    var stack = handler.getStackInSlot(slot);
                    if (!stack.isEmpty()) available.add(stack.copyWithCount(1), Math.min(stack.getCount(), 1_000_000_000));
                }
            }
            stock.add(available);
            stock.contributingLinks++;
            sources.add(new Source(machine, available));
        }
    }

    static void recipient(ServerLevel level, String address) {
        String name = PhantomAddressRules.playerName(address);
        var player = name == null ? null : level.getServer().getPlayerList().getPlayerByName(name);
        if (player == null || !player.isAlive() || !AirCourierDimensionRules.canTarget(level, player.level().dimension()))
            throw new Refusal("仅支持寄给可送达的在线玩家，请填写 @玩家名");
    }

    private record Allocation(ItemStack item, int amount) {}
    private final Map<PackagerBlockEntity, List<Allocation>> plan = new LinkedHashMap<>();

    void prepare(PackageOrderWithCrafts order) {
        if (order.isEmpty() || order.stacks().size() > 256) throw new Refusal("订单为空或过大");
        InventorySummary wanted = new InventorySummary();
        for (var line : order.stacks()) {
            if (line.stack.isEmpty() || line.count <= 0 || line.count > 64000) throw new Refusal("无效的取货数量");
            wanted.add(line);
        }
        for (var line : wanted.getStacks()) {
            int remaining = line.count;
            for (var source : sources) {
                int count = Math.min(remaining, source.available.getCountOf(line.stack));
                if (count <= 0) continue;
                plan.computeIfAbsent(source.machine, k -> new ArrayList<>()).add(new Allocation(line.stack, count));
                remaining -= count;
                if (remaining == 0) break;
            }
            if (remaining != 0) throw new Refusal(SHORT);
        }
        for (var entry : plan.entrySet()) {
            if (entry.getKey().isTooBusyFor(LogisticallyLinkedBehaviour.RequestType.PLAYER))
                throw new Refusal("打包机繁忙，请稍后重试");
            // Create attempts at most 100 packages per machine. Bound by the worst case.
            int stacks = 0;
            for (var a : entry.getValue()) {
                int size = a.item.getItem().canFitInsideContainerItems() && !PackageItem.isPackage(a.item)
                    ? Math.min(64, a.item.getMaxStackSize()) : 1;
                stacks += Math.ceilDiv(a.amount, size);
            }
            if (stacks > 100) throw new Refusal("订单过大，请分批取货");
        }
    }

    int machines() { return plan.size(); }

    void findDispatchChunks(ServerLevel level, Footprint footprint, String address) {
        for (var machine : plan.keySet()) Warehouse.findDispatchChunks(level, footprint, machine.getBlockPos(), address);
    }

    void checkExtractable() {
        for (var entry : plan.entrySet()) {
            var handler = entry.getKey().targetInventory.getInventory();
            if (handler == null) throw new Refusal(SHORT);
            if (handler instanceof BottomlessItemHandler) continue;
            try {
                for (var line : entry.getValue()) {
                    int remaining = line.amount();
                    for (int slot = 0; remaining > 0 && slot < handler.getSlots(); slot++) {
                        var stored = handler.getStackInSlot(slot);
                        if (!ItemStack.isSameItemSameComponents(line.item(), stored)) continue;
                        int probe = Math.min(64, Math.min(stored.getMaxStackSize(), Math.min(stored.getCount(), remaining)));
                        var extracted = handler.extractItem(slot, probe, true);
                        if (!ItemStack.isSameItemSameComponents(line.item(), extracted)) continue;
                        remaining -= extracted.getCount() >= probe ? Math.min(remaining, stored.getCount()) : extracted.getCount();
                    }
                    if (remaining > 0) throw new Refusal("部分货物无法从容器取出，订单已取消");
                }
            } catch (Refusal expected) {
                throw expected;
            } catch (RuntimeException failure) {
                com.mojang.logging.LogUtils.getLogger().warn("Could not validate extraction at {}", entry.getKey().getBlockPos(), failure);
                throw new Refusal("容器取货验证失败，订单已取消");
            }
        }
    }

    void send(int id, String address, PackageOrderWithCrafts order) {
        var requests = LinkedListMultimap.<PackagerBlockEntity, PackagingRequest>create();
        int link = 0;
        var context = order;
        for (var entry : plan.entrySet()) {
            var last = new MutableBoolean(link == plan.size() - 1);
            for (var a : entry.getValue()) {
                requests.put(entry.getKey(), PackagingRequest.create(a.item, a.amount, address, link, last, 0, id, context));
                context = null;
            }
            link++;
        }
        LogisticsManager.performPackageRequests(requests);
    }
}
