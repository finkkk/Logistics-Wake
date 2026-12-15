package io.github.finkkk.logisticswake;

import com.yision.phantom.content.logistics.tunablePortableTicker.*;
import com.yision.phantom.logistics.courier.AirCourierBeltHooks;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.Create;
import com.simibubi.create.content.logistics.BigItemStack;
import com.simibubi.create.content.logistics.box.PackageItem;
import com.simibubi.create.content.logistics.packager.*;
import com.simibubi.create.content.logistics.packagerLink.PackagerLinkBlock;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import com.simibubi.create.content.logistics.vault.ItemVaultBlock;
import com.simibubi.create.content.logistics.vault.ItemVaultBlockEntity;
import net.minecraft.core.*;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.ChestType;
import java.util.List;
import java.util.ArrayList;
import net.minecraft.gametest.framework.*;
import net.minecraft.server.level.*;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.gametest.*;

@GameTestHolder("logisticswake")
@PrefixGameTestTemplate(false)
public final class WakeGameTests {
    @GameTest(template = "empty", timeoutTicks = 1000)
    public static void isolatedWarehouse(GameTestHelper test) {
        var level = test.getLevel();
        var chunk = new ChunkPos(142, -143);
        var machine = new BlockPos(chunk.getMinBlockX() + 3, 110, chunk.getMiddleBlockZ());
        var unrelatedToBelt = new ChunkPos(chunk.x, chunk.z - 1).getMiddleBlockPosition(115);
        var link = machine.above();
        var linkPos = GlobalPos.of(level.dimension(), link);
        var network = java.util.UUID.randomUUID();
        var login = TestPlayer.connect(level);
        var player = login.player();
        var iron = new ItemStack(Items.IRON_INGOT);
        var ticker = new CountingTicker(machine);
        var adjacentTicker = new CountingTicker(unrelatedToBelt);
        var drop = new ItemEntity(level, unrelatedToBelt.getX() + 0.5, unrelatedToBelt.getY() + 1,
            unrelatedToBelt.getZ() + 0.5, new ItemStack(Items.COBBLESTONE));
        test.startSequence().thenExecute(() -> {
            level.setBlockAndUpdate(unrelatedToBelt, Blocks.STONE.defaultBlockState());
            level.addFreshEntity(drop);
            level.addBlockEntityTicker(adjacentTicker);
            level.setBlock(machine.east(), Blocks.BARREL.defaultBlockState(), 2);
            level.setBlock(machine, AllBlocks.PACKAGER.getDefaultState().setValue(PackagerBlock.FACING, Direction.WEST), 2);
            level.setBlock(link, AllBlocks.STOCK_LINK.getDefaultState().setValue(PackagerLinkBlock.FACE, AttachFace.FLOOR), 2);
            var beltStart = machine.west(2).below();
            var portPos = machine.west();
            level.setBlock(portPos, com.yision.phantom.registry.AllBlocks.PHANTOMPORT.getDefaultState()
                .setValue(com.yision.phantom.block.phantomport.PhantomPortBlock.FACING, Direction.WEST), 2);
            var port = (com.yision.phantom.block.phantomport.PhantomPortBlockEntity) level.getBlockEntity(portPos);
            port.clearContent();
            port.getCarrierInventory().setStackInSlot(0, com.yision.phantom.registry.AllItems.MINI_PHANTOM.asStack());
            var beltEnd = beltStart.west(3);
            var shaft = AllBlocks.SHAFT.getDefaultState().setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.AXIS, Direction.Axis.Z);
            level.setBlock(beltStart, shaft, 2);
            level.setBlock(beltEnd, shaft, 2);
            com.simibubi.create.content.kinetics.belt.item.BeltConnectorItem.createBelts(level, beltStart, beltEnd);
            com.simibubi.create.content.kinetics.belt.BeltBlock.initBelt(level, beltStart);
            var motorPos = beltStart.north();
            level.setBlock(motorPos, AllBlocks.CREATIVE_MOTOR.getDefaultState()
                .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.FACING, Direction.SOUTH), 2);
            var motor = (com.simibubi.create.content.kinetics.motor.CreativeMotorBlockEntity) level.getBlockEntity(motorPos);
            motor.generatedSpeed.setValue(128);
            level.setBlock(beltStart.above(), AllBlocks.ANDESITE_FUNNEL.getDefaultState()
                .setValue(com.simibubi.create.content.logistics.funnel.FunnelBlock.FACING, Direction.WEST)
                .setValue(com.simibubi.create.content.logistics.funnel.FunnelBlock.EXTRACTING, true), 2);
            var supply = (com.simibubi.create.content.logistics.packagerLink.PackagerLinkBlockEntity) level.getBlockEntity(link);
            supply.behaviour.freqId = network;
            Create.LOGISTICS.linkAdded(network, linkPos, player.getUUID());
            ((BarrelBlockEntity) level.getBlockEntity(machine.east())).setItem(0, iron.copyWithCount(40));
            level.addBlockEntityTicker(ticker);
            var tickerItem = com.yision.phantom.registry.AllItems.TUNABLE_PORTABLE_TICKER.asStack();
            var card = com.yision.phantom.registry.AllItems.STORAGE_CHANNEL_EXTENSION_CARD.asStack();
            com.yision.phantom.item.storagecard.StorageChannelExtensionCardItem.assignFrequency(card, player, network);
            TunablePortableTickerItem.setCards(tickerItem, List.of(card));
            player.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND, tickerItem);
            var locator = TunablePortableTickerLocator.fromHand(net.minecraft.world.InteractionHand.MAIN_HAND);
            TunablePortableTickerItem.openMenu(player, locator, false);
            test.assertTrue(player.containerMenu instanceof TunablePortableTickerMenu, "remote channel was blocked at open");
            var menu = (TunablePortableTickerMenu) player.containerMenu;
            test.assertTrue(LogisticsWake.stock(player, network).isEmpty(), "opening the menu woke the remote warehouse");
            try {
                level.getServer().getCommands().getDispatcher().execute("logisticswake wake " + menu.sessionId,
                    player.createCommandSourceStack());
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
                throw new IllegalStateException(e);
            }
        }).thenWaitUntil(() -> test.assertTrue(LogisticsWake.stock(player, network).getCountOf(iron) == 40,
            "warehouse stock did not become available in the open menu"))
            .thenExecuteAfter(4, () -> {
                var barrel = (BarrelBlockEntity) level.getBlockEntity(machine.east());
                test.assertTrue(LogisticsWake.stock(player, network).getCountOf(iron) == 40, "missing port hid warehouse stock");
                test.assertTrue(ticker.ticks == 0 && barrel.getItem(0).getCount() == 40, "view ran warehouse equipment");
                test.assertTrue(!level.getChunkSource().isPositionTicking(chunk.toLong()), "view reached block ticking");
                test.assertTrue(adjacentTicker.ticks == 0, "view ran equipment outside the storage footprint");
                var address = "@" + player.getGameProfile().getName();
                var request = PackageOrderWithCrafts.simple(List.of(new BigItemStack(iron, 40)));
                var incomplete = PackageOrderWithCrafts.simple(List.of(new BigItemStack(iron, 32), new BigItemStack(iron, 32)));
                test.assertTrue(!LogisticsWake.order(player, network, incomplete, address), "accepted incomplete order");
                test.assertTrue(!LogisticsWake.order(player, network, request, "@offline"), "accepted offline recipient");
                var menu = (TunablePortableTickerMenu) player.containerMenu;
                new WakeOrder(java.util.UUID.randomUUID(), request, address).submit(player);
                test.assertTrue(!login.messages().contains("[物流唤醒] 正在加载本单的完整发货区域"), "old terminal session queued an order");
                new WakeOrder(menu.sessionId, request, address).submit(player);
                test.assertTrue(login.messages().contains("[物流唤醒] 正在加载本单的完整发货区域"), "remote order packet did not queue the order: " + login.messages());
                test.assertTrue(!LogisticsWake.order(player, network, request, address), "accepted duplicate pending order");
                test.assertTrue(barrel.getItem(0).getCount() == 40, "queued order deducted before dispatch");
            }).thenWaitUntil(() -> test.assertTrue(login.messages().contains("[物流唤醒] 已从临时唤醒的仓库提交取货订单"),
            "order did not dispatch")).thenWaitUntil(() -> {
                test.assertTrue(adjacentTicker.ticks > 0, "dispatch did not run equipment outside the recognized shipping chain");
                test.assertTrue(level.isPositionEntityTicking(unrelatedToBelt), "dispatch did not entity-tick the whole area");
                test.assertTrue(level.getEntity(drop.getUUID()) instanceof ItemEntity item && item.getAge() > 0,
                    "dispatch did not advance an item entity elsewhere in the area");
                test.assertTrue(!com.yision.phantom.logistics.courier.AirCourierTaskManager.getHudSnapshots(level.getServer()).isEmpty(),
                    "no courier launched from the warehouse belt");
            }).thenExecute(() -> {
                try (login) {
                    var barrel = (BarrelBlockEntity) level.getBlockEntity(machine.east());
                    test.assertTrue(ticker.ticks > 0 && barrel.getItem(0).isEmpty(), "Create did not pack the promoted order");
                    test.assertTrue(LogisticsWake.stock(player, network).getCountOf(iron) == 0, "stale stock after dispatch");
                } finally {
                    ticker.removed = true;
                    adjacentTicker.removed = true;
                    var remainingDrop = level.getEntity(drop.getUUID());
                    if (remainingDrop != null) remainingDrop.discard();
                    Create.LOGISTICS.linkRemoved(network, linkPos);
                }
            }).thenSucceed();
    }

    @GameTest(template = "empty", timeoutTicks = 6000)
    public static void sleepingDimensionPreviewAndDispatch(GameTestHelper test) {
        var level = test.getLevel().getServer().getLevel(Level.NETHER);
        var access = (WarehouseTickAccess) level;
        var chunk = new ChunkPos(13, 13);
        var area = new Warehouse.Area(level.dimension(), java.util.UUID.randomUUID());
        var tickets = new WakeTickets(level.getServer(), () -> 1, () -> 4);
        test.startSequence().thenWaitUntil(() -> test.assertTrue(access.logisticswake$isDimensionIdle(), "Nether still ticking naturally"))
            .thenExecute(() -> level.getChunk(chunk.x, chunk.z))
            .thenWaitUntil(() -> test.assertTrue(!WakeTickets.readable(level, chunk), "Nether fixture chunk still loaded"))
            .thenExecute(() -> {
                test.assertTrue(tickets.acquire(area), "could not reserve warehouse");
                tickets.include(area, List.of(chunk));
            }).thenWaitUntil(() -> test.assertTrue(tickets.ready(area), "view chunk did not load"))
            .thenExecute(() -> {
                try {
                    test.assertTrue(!level.shouldTickBlocksAt(chunk.toLong()), "read-only ticket enables ticks in empty dimension");
                    test.assertTrue(tickets.promote(area, 1, java.util.Set.of(chunk)), "dispatch did not add a stronger ticket");
                } catch (RuntimeException failure) {
                    tickets.release(area);
                    throw failure;
                }
            }).thenWaitUntil(() -> test.assertTrue(tickets.dispatchReady(level, java.util.Set.of(chunk)), "dispatch chunk did not tick"))
            .thenExecute(() -> {
                tickets.demote(1);
                test.assertTrue(tickets.ready(area), "view lost its ticket after dispatch");
                tickets.release(area);
            }).thenSucceed();
    }
    @GameTest(template = "empty", timeoutTicks = 1200)
    public static void crossChunkDoubleChestPreview(GameTestHelper test) {
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var left = chest.setValue(ChestBlock.TYPE, ChestType.LEFT);
        var right = chest.setValue(ChestBlock.TYPE, ChestType.RIGHT);
        checkCrossChunkStorage(test, new ChunkPos(161, -161), left, right, 37, StorageKind.CHEST);
    }

    @GameTest(template = "empty", timeoutTicks = 1200)
    public static void crossChunkSophisticatedDoubleChestPreview(GameTestHelper test) {
        if (!net.neoforged.fml.ModList.get().isLoaded("sophisticatedstorage")) {
            test.succeed();
            return;
        }
        var block = net.minecraft.core.registries.BuiltInRegistries.BLOCK
            .get(net.minecraft.resources.ResourceLocation.parse("sophisticatedstorage:chest"));
        var chest = block.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var left = chest.setValue(ChestBlock.TYPE, ChestType.LEFT);
        var right = chest.setValue(ChestBlock.TYPE, ChestType.RIGHT);
        checkCrossChunkStorage(test, new ChunkPos(193, -193), left, right, 41, StorageKind.SOPHISTICATED_CHEST);
    }

    @GameTest(template = "empty", timeoutTicks = 1200)
    public static void crossChunkVaultPreview(GameTestHelper test) {
        var vault = AllBlocks.ITEM_VAULT.getDefaultState().setValue(ItemVaultBlock.HORIZONTAL_AXIS, Direction.Axis.X);
        checkCrossChunkStorage(test, new ChunkPos(179, -179), vault, vault, 49, StorageKind.VAULT);
    }

    @GameTest(template = "empty", timeoutTicks = 1200)
    public static void crossChunkDrawerControllerPreview(GameTestHelper test) {
        if (!net.neoforged.fml.ModList.get().isLoaded("storagedrawers")) {
            test.succeed();
            return;
        }
        var blocks = net.minecraft.core.registries.BuiltInRegistries.BLOCK;
        var controller = blocks.get(net.minecraft.resources.ResourceLocation.parse("storagedrawers:controller")).defaultBlockState();
        var drawer = blocks.get(net.minecraft.resources.ResourceLocation.parse("storagedrawers:oak_full_drawers_1")).defaultBlockState();
        checkCrossChunkStorage(test, new ChunkPos(168, -168), controller, drawer, 700, StorageKind.DRAWER);
    }

    @GameTest(template = "empty", timeoutTicks = 1200)
    public static void placedBackpackPreview(GameTestHelper test) {
        if (!net.neoforged.fml.ModList.get().isLoaded("sophisticatedbackpacks")) {
            test.succeed();
            return;
        }
        var level = test.getLevel();
        var machine = new ChunkPos(174, -174).getMiddleBlockPosition(115);
        var link = machine.above();
        var pos = machine.east();
        var id = net.minecraft.resources.ResourceLocation.parse("sophisticatedbackpacks:backpack");
        var block = net.minecraft.core.registries.BuiltInRegistries.BLOCK.get(id);
        var item = net.minecraft.core.registries.BuiltInRegistries.ITEM.get(id);
        var items = net.neoforged.neoforge.capabilities.Capabilities.ItemHandler.BLOCK;
        var network = java.util.UUID.randomUUID();
        var iron = new ItemStack(Items.IRON_INGOT, 53);
        var login = TestPlayer.connect(level);
        var player = login.player();
        var linkPos = GlobalPos.of(level.dimension(), link);
        test.startSequence().thenExecute(() -> {
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(pos, block.defaultBlockState(), 2);
            var backpack = level.getBlockEntity(pos);
            try {
                backpack.getClass().getMethod("setBackpack", ItemStack.class).invoke(backpack, new ItemStack(item));
                var wrapper = backpack.getClass().getMethod("getBackpackWrapper").invoke(backpack);
                var contents = (net.neoforged.neoforge.items.IItemHandlerModifiable)
                    wrapper.getClass().getMethod("getInventoryHandler").invoke(wrapper);
                contents.setStackInSlot(0, iron.copy());
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Could not initialize placed backpack", failure);
            }
            var handler = level.getCapability(items, pos, Direction.UP);
            test.assertTrue(handler != null && handler.getStackInSlot(0).getCount() == 53, "backpack fixture did not accept stock");
            level.setBlock(machine, AllBlocks.PACKAGER.getDefaultState().setValue(PackagerBlock.FACING, Direction.WEST), 2);
            level.setBlock(link, AllBlocks.STOCK_LINK.getDefaultState().setValue(PackagerLinkBlock.FACE, AttachFace.FLOOR), 2);
            var supply = (com.simibubi.create.content.logistics.packagerLink.PackagerLinkBlockEntity) level.getBlockEntity(link);
            supply.behaviour.freqId = network;
            Create.LOGISTICS.linkAdded(network, linkPos, player.getUUID());
        }).thenWaitUntil(() -> test.assertTrue(LogisticsWake.open(player, network), "backpack warehouse still loading"))
            .thenExecute(() -> {
                try (login) {
                    test.assertTrue(level.getCapability(items, pos, Direction.UP).getStackInSlot(0).getCount() == 53,
                        "backpack preview changed real stock");
                    int actual = LogisticsWake.accurateStock(player, network).getCountOf(iron);
                    test.assertTrue(actual == 53, "backpack preview read " + actual + " instead of 53, notices " + login.messages());
                } finally {
                    Create.LOGISTICS.linkRemoved(network, linkPos);
                }
            }).thenSucceed();
    }

    private enum StorageKind { CHEST, SOPHISTICATED_CHEST, VAULT, DRAWER }

    private static void checkCrossChunkStorage(GameTestHelper test, ChunkPos first, BlockState entry,
                                               BlockState storage, int amount, StorageKind kind) {
        var level = test.getLevel();
        var network = java.util.UUID.randomUUID();
        var machine = new BlockPos(first.getMaxBlockX() - 1, 115, first.getMiddleBlockZ());
        var link = machine.above();
        var linkPos = GlobalPos.of(level.dimension(), link);
        var other = machine.east(2);
        var second = new ChunkPos(other);
        var iron = new ItemStack(Items.IRON_INGOT, amount);
        var login = TestPlayer.connect(level);
        var player = login.player();
        var items = net.neoforged.neoforge.capabilities.Capabilities.ItemHandler.BLOCK;
        test.startSequence().thenExecute(() -> {
            level.setBlock(machine.east(), Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(other, Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(machine.east(), entry, 2);
            level.setBlock(other, storage, 2);
            level.setBlock(machine, AllBlocks.PACKAGER.getDefaultState().setValue(PackagerBlock.FACING, Direction.WEST), 2);
            level.setBlock(link, AllBlocks.STOCK_LINK.getDefaultState().setValue(PackagerLinkBlock.FACE, AttachFace.FLOOR), 2);
            var supply = (com.simibubi.create.content.logistics.packagerLink.PackagerLinkBlockEntity) level.getBlockEntity(link);
            supply.behaviour.freqId = network;
            switch (kind) {
                case DRAWER -> {
                    var handler = level.getCapability(items, other, Direction.UP);
                    test.assertTrue(handler != null && handler.insertItem(1, iron.copy(), false).isEmpty(),
                        "drawer fixture did not accept its test stock");
                }
                case CHEST -> ((ChestBlockEntity) level.getBlockEntity(other)).setItem(0, iron.copy());
                case SOPHISTICATED_CHEST -> {
                    var main = level.getBlockEntity(other);
                    var part = level.getBlockEntity(machine.east());
                    try {
                        part.getClass().getMethod("joinWithChest", main.getClass()).invoke(part, main);
                        var wrapper = main.getClass().getMethod("getStorageWrapper").invoke(main);
                        var inventory = (net.neoforged.neoforge.items.IItemHandlerModifiable)
                            wrapper.getClass().getMethod("getInventoryHandler").invoke(wrapper);
                        inventory.setStackInSlot(30, iron.copy());
                    } catch (ReflectiveOperationException failure) {
                        throw new IllegalStateException("Could not join sophisticated chests", failure);
                    }
                }
                case VAULT -> {
                    var controller = (ItemVaultBlockEntity) level.getBlockEntity(machine.east());
                    var part = (ItemVaultBlockEntity) level.getBlockEntity(other);
                    controller.setHeight(2);
                    controller.preventConnectivityUpdate();
                    controller.notifyMultiUpdated();
                    part.setController(machine.east());
                    part.preventConnectivityUpdate();
                    part.getInventoryOfBlock().setStackInSlot(0, iron.copy());
                }
            }
            Create.LOGISTICS.linkAdded(network, linkPos, player.getUUID());
        }).thenWaitUntil(() -> test.assertTrue(!WakeTickets.readable(level, second), "fixture chunk still loaded"))
            .thenWaitUntil(() -> test.assertTrue(LogisticsWake.open(player, network), "warehouse still loading"))
            .thenExecute(() -> {
                try (login) {
                    test.assertTrue(WakeTickets.readable(level, second), "second storage chunk never loaded");
                    test.assertTrue(!level.getChunkSource().isPositionTicking(second.toLong()), "extra storage chunk was promoted for viewing");
                    for (int i = 0; i < 3; i++) {
                        int actual = LogisticsWake.accurateStock(player, network).getCountOf(iron);
                        if (actual != amount) {
                            var stockLink = (com.simibubi.create.content.logistics.packagerLink.PackagerLinkBlockEntity)
                                level.getBlockEntity(link);
                            var packager = (PackagerBlockEntity) level.getBlockEntity(machine);
                            var handler = packager.targetInventory.getInventory();
                            test.fail("expected " + amount + " in preview, got " + actual + ", same network "
                                + network.equals(stockLink.behaviour.freqId) + ", target " + packager.targetInventory.getTarget()
                                + ", slots " + (handler == null ? "missing" : handler.getSlots())
                                + ", native " + LogisticsWake.usesNative(player, network) + ", notices " + login.messages());
                        }
                    }
                    ItemStack stored = switch (kind) {
                        case DRAWER -> level.getCapability(items, other, Direction.UP).getStackInSlot(1);
                        case CHEST -> ((ChestBlockEntity) level.getBlockEntity(other)).getItem(0);
                        case SOPHISTICATED_CHEST -> level.getCapability(items, other, Direction.UP).getStackInSlot(30);
                        case VAULT -> ((ItemVaultBlockEntity) level.getBlockEntity(other)).getInventoryOfBlock().getStackInSlot(0);
                    };
                    test.assertTrue(stored.getCount() == amount, "preview changed real inventory");
                } finally {
                    Create.LOGISTICS.linkRemoved(network, linkPos);
                }
            }).thenSucceed();
    }
    private static final class CountingTicker implements TickingBlockEntity {
        private final BlockPos position;
        private int ticks;
        private boolean removed;

        private CountingTicker(BlockPos position) { this.position = position; }
        @Override public void tick() { ticks++; }
        @Override public boolean isRemoved() { return removed; }
        @Override public BlockPos getPos() { return position; }
        @Override public String getType() { return "logisticswake:counting"; }
    }

    @GameTest(template = "empty")
    public static void dispatchAreaCoversWarehouse(GameTestHelper test) {
        var level = test.getLevel();
        var area = new Warehouse.Area(level.dimension(), java.util.UUID.randomUUID());
        int[] cap = {9};
        var tickets = new WakeTickets(level.getServer(), () -> 1, () -> cap[0]);
        test.assertTrue(tickets.acquire(area), "could not reserve warehouse");
        try {
            var first = new ChunkPos(185, -185);
            var last = new ChunkPos(187, -185);
            tickets.include(area, List.of(first, last));
            var expected = ChunkPos.rangeClosed(new ChunkPos(185, -186), new ChunkPos(187, -184)).toList();
            test.assertTrue(tickets.dispatchArea(area).equals(new java.util.HashSet<>(expected)),
                "nine chunks did not cover the three-chunk warehouse and its adjacent equipment");

            cap[0] = 2;
            try {
                tickets.dispatchArea(area);
                test.fail("accepted a dispatch rectangle larger than the quota");
            } catch (Warehouse.Refusal refusal) {
                test.assertTrue(refusal.getMessage().contains("需要 3 个区块"), "refusal omitted required area");
            }
            test.assertTrue(!tickets.runsIn(level.dimension()), "planning acquired ticking tickets");
        } finally {
            tickets.release(area);
        }
        test.succeed();
    }

    @GameTest(template = "empty", timeoutTicks = 600)
    public static void loadedWarehousesBypassWake(GameTestHelper test) {
        var level = test.getLevel();
        var first = new ChunkPos(125, -125);
        var second = new ChunkPos(127, -125);
        level.setChunkForced(first.x, first.z, true);
        level.setChunkForced(second.x, second.z, true);
        test.startSequence().thenWaitUntil(() -> {
            test.assertTrue(level.getChunkSource().isPositionTicking(first.toLong()), "first warehouse not ticking");
            test.assertTrue(level.getChunkSource().isPositionTicking(second.toLong()), "second warehouse not ticking");
        }).thenExecute(() -> {
            var network = java.util.UUID.randomUUID();
            var one = GlobalPos.of(level.dimension(), first.getMiddleBlockPosition(80));
            var two = GlobalPos.of(level.dimension(), second.getMiddleBlockPosition(80));
            var unloaded = GlobalPos.of(level.dimension(), new ChunkPos(125, -145).getMiddleBlockPosition(80));
            var remote = java.util.UUID.randomUUID();
            try (var login = TestPlayer.connect(level)) {
                Create.LOGISTICS.linkAdded(network, one, login.player().getUUID());
                Create.LOGISTICS.linkAdded(network, two, login.player().getUUID());
                test.assertTrue(LogisticsWake.usesNative(login.player(), network), "loaded channel did not use native logistics");
                test.assertTrue(LogisticsWake.open(login.player(), network), "loaded multi-warehouse channel was blocked");
                test.assertTrue(login.messages().stream().noneMatch(message -> message.startsWith("[物流唤醒]")),
                    "native open got a wake notice");
                Create.LOGISTICS.linkAdded(network, unloaded, login.player().getUUID());
                test.assertTrue(!LogisticsWake.usesNative(login.player(), network), "unloaded supplier was silently omitted");
                Create.LOGISTICS.linkRemoved(network, unloaded);
                Create.LOGISTICS.linkAdded(remote, unloaded, login.player().getUUID());
                var player = login.player();
                var ticker = com.yision.phantom.registry.AllItems.TUNABLE_PORTABLE_TICKER.asStack();
                var localCard = com.yision.phantom.registry.AllItems.STORAGE_CHANNEL_EXTENSION_CARD.asStack();
                var remoteCard = localCard.copy();
                com.yision.phantom.item.storagecard.StorageChannelExtensionCardItem.assignFrequency(localCard, player, network);
                com.yision.phantom.item.storagecard.StorageChannelExtensionCardItem.assignFrequency(remoteCard, player, remote);
                TunablePortableTickerItem.setCards(ticker, List.of(localCard, remoteCard));
                player.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND, ticker);
                var locator = TunablePortableTickerLocator.fromHand(net.minecraft.world.InteractionHand.MAIN_HAND);
                TunablePortableTickerItem.openMenu(player, locator, false);
                new TunablePortableTickerSelectChannelPacket(locator, 1).handle(player);
                test.assertTrue(player.containerMenu instanceof TunablePortableTickerMenu menu && menu.sessionNetwork.equals(remote),
                    "selecting the sleeping channel left the previous menu in place");
                new TunablePortableTickerSelectChannelPacket(locator, 0).handle(player);
                test.assertTrue(player.containerMenu instanceof TunablePortableTickerMenu menu
                    && menu.sessionNetwork.equals(network) && LogisticsWake.usesNative(player, network),
                    "switching back did not restore the native channel");
            } finally {
                Create.LOGISTICS.linkRemoved(network, one);
                Create.LOGISTICS.linkRemoved(network, two);
                Create.LOGISTICS.linkRemoved(network, unloaded);
                Create.LOGISTICS.linkRemoved(remote, unloaded);
                level.setChunkForced(first.x, first.z, false);
                level.setChunkForced(second.x, second.z, false);
            }
        }).thenSucceed();
    }

    private record TestPlayer(ServerPlayer player, io.netty.channel.embedded.EmbeddedChannel channel, List<String> messages)
            implements AutoCloseable {
        static TestPlayer connect(ServerLevel level) {
            var server = level.getServer();
            var id = java.util.UUID.randomUUID();
            var profile = new com.mojang.authlib.GameProfile(id, "Wake" + id.toString().substring(0, 8));
            var cookie = net.minecraft.server.network.CommonListenerCookie.createInitial(profile, false);
            var messages = new ArrayList<String>();
            var player = new ServerPlayer(server, level, profile, cookie.clientInformation()) {
                @Override public void sendSystemMessage(Component message, boolean overlay) {
                    messages.add(message.getString());
                    super.sendSystemMessage(message, overlay);
                }
            };
            var connection = new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND);
            var channel = new io.netty.channel.embedded.EmbeddedChannel(connection);
            net.neoforged.neoforge.network.registration.NetworkRegistry.configureMockConnection(connection);
            server.getPlayerList().placeNewPlayer(connection, player, cookie);
            return new TestPlayer(player, channel, messages);
        }

        @Override public void close() {
            player.server.getPlayerList().remove(player);
            channel.finishAndReleaseAll();
        }
    }

    @GameTest(template = "empty")
    public static void warehouseLimitAndSharedChunkTickets(GameTestHelper test) {
        var level = test.getLevel();
        var center = new ChunkPos(136, -136);
        var next = new ChunkPos(center.x + 1, center.z);
        var extra = new ChunkPos(center.x + 2, center.z);
        var sameLink = java.util.Set.of(GlobalPos.of(level.dimension(), center.getMiddleBlockPosition(64)));
        var first = Warehouse.areaFor(java.util.UUID.randomUUID(), sameLink);
        var second = Warehouse.areaFor(java.util.UUID.randomUUID(), sameLink);
        var spare = new Warehouse.Area(level.dimension(), java.util.UUID.randomUUID());
        var tickets = new WakeTickets(level.getServer(), () -> 2, () -> 2);
        test.assertTrue(tickets.acquire(first) && tickets.acquire(second), "warehouse quota too small");
        test.assertTrue(!tickets.acquire(spare), "warehouse quota was exceeded");
        tickets.include(first, List.of(center, next));
        tickets.include(second, List.of(next));
        test.assertTrue(tickets.chunks() == 2, "overlap did not share view tickets");
        try {
            tickets.include(first, List.of(extra));
            test.fail("warehouse exceeded its chunk limit");
        } catch (Warehouse.Refusal e) {
            test.assertTrue(e.getMessage().contains("3 个区块"), "wrong chunk limit notice");
        }
        test.assertTrue(tickets.chunks() == 2, "failed expansion changed the ticket set");
        tickets.release(first);
        test.assertTrue(tickets.chunks() == 1, "shared view was released too early");
        tickets.release(second);
        test.assertTrue(tickets.warehouses() == 0 && tickets.chunks() == 0, "view tickets leaked");
        test.succeed();
    }

    @GameTest(template = "empty")
    public static void overLimitChannelNeverOpens(GameTestHelper test) {
        var level = test.getLevel();
        int limit = 16; // The test server uses the default warehouse limit.
        var network = java.util.UUID.randomUUID();
        var links = new ArrayList<GlobalPos>();
        try (var login = TestPlayer.connect(level)) {
            for (int index = 0; index <= limit; index++) {
                var chunk = new ChunkPos(240 + index, -240);
                var link = GlobalPos.of(level.dimension(), chunk.getMiddleBlockPosition(110));
                links.add(link);
                Create.LOGISTICS.linkAdded(network, link, login.player().getUUID());
            }
            test.assertTrue(!LogisticsWake.open(login.player(), network), "over-limit channel opened");
            String expected = "仓库至少需要 " + (limit + 1) + " 个区块，当前上限为 " + limit;
            test.assertTrue(login.messages().stream().anyMatch(message -> message.contains(expected)),
                "chunk limit notice was missing: " + login.messages());
            for (GlobalPos link : links) {
                test.assertTrue(!WakeTickets.readable(level, new ChunkPos(link.pos())), "over-limit channel began loading");
            }
        } finally {
            for (GlobalPos link : links) Create.LOGISTICS.linkRemoved(network, link);
        }
        test.succeed();
    }

    @GameTest(template = "empty")
    public static void phantomHooks(GameTestHelper test) {
        for (var type : new Class<?>[] {TunablePortableTickerItem.class, PortableTickerStockData.class, AirCourierBeltHooks.class}) {
            boolean installed = java.util.Arrays.stream(type.getDeclaredMethods())
                .anyMatch(m -> m.getName().contains("logisticswake") || m.getName().equals("getRecentSummary"));
            test.assertTrue(installed, "Missing mixin for " + type.getSimpleName());
        }
        test.succeed();
    }
}
