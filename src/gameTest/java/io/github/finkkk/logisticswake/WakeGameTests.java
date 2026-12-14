package io.github.finkkk.logisticswake;

import com.yision.phantom.content.logistics.tunablePortableTicker.*;
import com.yision.phantom.logistics.courier.AirCourierBeltHooks;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.kinetics.belt.*;
import com.simibubi.create.content.kinetics.belt.transport.TransportedItemStack;
import com.simibubi.create.content.kinetics.chainConveyor.ChainConveyorBlockEntity;
import com.yision.phantom.item.miniphantom.MiniPhantomItem;
import com.simibubi.create.Create;
import com.simibubi.create.content.logistics.BigItemStack;
import com.simibubi.create.content.logistics.box.PackageItem;
import com.simibubi.create.content.logistics.funnel.FunnelBlock;
import com.simibubi.create.content.logistics.packager.*;
import com.simibubi.create.content.logistics.packagerLink.PackagerLinkBlock;
import com.simibubi.create.content.logistics.packagePort.PackagePortTarget.ChainConveyorFrogportTarget;
import com.simibubi.create.content.logistics.packagePort.frogport.FrogportBlockEntity;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import com.yision.phantom.block.phantomport.PhantomPortBlock;
import net.minecraft.core.*;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.properties.AttachFace;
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
    @GameTest(template = "empty", timeoutTicks = 600)
    public static void isolatedWarehouse(GameTestHelper test) {
        var level = test.getLevel();
        var pos = new ChunkPos(142, -142);
        var machine = pos.getMiddleBlockPosition(110);
        var link = machine.above();
        var linkPos = GlobalPos.of(level.dimension(), link);
        var second = GlobalPos.of(level.dimension(), link.east(32));
        var network = java.util.UUID.randomUUID();
        var connection = TestPlayer.connect(level);
        var player = connection.player();
        Create.LOGISTICS.linkAdded(network, linkPos, player.getUUID());
        Create.LOGISTICS.linkAdded(network, second, player.getUUID());
        test.assertTrue(!LogisticsWake.open(player, network), "accepted a channel with two unloaded warehouses");
        test.assertTrue(!level.hasChunkAt(link) && !level.hasChunkAt(second.pos()), "unexpectedly loaded warehouse");
        Create.LOGISTICS.linkRemoved(network, second);
        test.assertTrue(!LogisticsWake.open(player, network), "unloaded warehouse should wait for its ticket");
        test.assertTrue(connection.messages().contains("[物流唤醒] 正在唤醒仓库，请稍后再次右键"), "missing wake start message");
        test.startSequence().thenWaitUntil(() -> test.assertTrue(level.getChunkSource().isPositionTicking(pos.toLong()),
            "automatic warehouse ticket did not start block ticking")).thenExecute(() -> {
            try {
                var start = machine.west(2).below();
                level.setBlock(machine.east(), Blocks.BARREL.defaultBlockState(), 2);
                level.setBlock(machine, AllBlocks.PACKAGER.getDefaultState().setValue(PackagerBlock.FACING, Direction.WEST), 2);
                level.setBlock(link, AllBlocks.STOCK_LINK.getDefaultState().setValue(PackagerLinkBlock.FACE, AttachFace.FLOOR), 2);
                var portState = com.yision.phantom.registry.AllBlocks.PHANTOMPORT.getDefaultState()
                    .setValue(PhantomPortBlock.FACING, Direction.WEST);
                for (int i = 0; i < 3; i++) {
                    var part = i == 0 ? BeltPart.START : i == 1 ? BeltPart.MIDDLE : BeltPart.END;
                    level.setBlock(start.west(i), AllBlocks.BELT.getDefaultState()
                        .setValue(BeltBlock.HORIZONTAL_FACING, Direction.WEST).setValue(BeltBlock.PART, part), 2);
                    var belt = (BeltBlockEntity) level.getBlockEntity(start.west(i));
                    belt.setController(start);
                    belt.index = i;
                    belt.beltLength = 3;
                    belt.setSpeed(128);
                }
                level.setBlock(start.above(), AllBlocks.ANDESITE_FUNNEL.getDefaultState()
                    .setValue(FunnelBlock.FACING, Direction.WEST).setValue(FunnelBlock.EXTRACTING, true), 2);
                var packager = (PackagerBlockEntity) level.getBlockEntity(machine);
                packager.targetInventory.findNewCapability();
                var supply = (com.simibubi.create.content.logistics.packagerLink.PackagerLinkBlockEntity) level.getBlockEntity(link);
                supply.behaviour.freqId = network;
                var barrel = (BarrelBlockEntity) level.getBlockEntity(machine.east());
                var iron = new ItemStack(Items.IRON_INGOT);
                barrel.setItem(0, iron.copyWithCount(40));
                var area = Warehouse.Area.at(linkPos);
                test.assertTrue(!LogisticsWake.usesNative(player, network), "wake ticket bypassed wake validation");
                test.assertTrue(LogisticsWake.open(player, network), "missing port prevented opening the terminal");
                test.assertTrue(connection.messages().contains("[物流唤醒] 仓库已唤醒，可以查看库存"), "missing wake confirmation");
                test.assertTrue(LogisticsWake.stock(player, network).getCountOf(iron) == 40, "missing port hid warehouse stock");
                barrel.setItem(0, iron.copyWithCount(41));
                test.assertTrue(LogisticsWake.stock(player, network).getCountOf(iron) == 40, "stock refresh did not reuse the snapshot");
                test.assertTrue(LogisticsWake.accurateStock(player, network).getCountOf(iron) == 41, "accurate stock used the display cache");
                barrel.setItem(0, iron.copyWithCount(40));
                var address = "@" + player.getGameProfile().getName();
                var request = PackageOrderWithCrafts.simple(List.of(new BigItemStack(iron, 40)));
                var incomplete = PackageOrderWithCrafts.simple(List.of(new BigItemStack(iron, 32), new BigItemStack(iron, 32)));
                test.assertTrue(!LogisticsWake.order(player, network, incomplete, address), "accepted incomplete order");

                Create.LOGISTICS.linkAdded(network, second, player.getUUID());
                test.assertTrue(!LogisticsWake.order(player, network, request, address), "accepted newly linked warehouse");
                Create.LOGISTICS.linkRemoved(network, second);
                level.setBlock(machine.west(), portState, 2);
                var controller = (BeltBlockEntity) level.getBlockEntity(start);
                controller.beltLength = 9;
                controller.setSpeed(0);
                test.assertTrue(LogisticsWake.accurateStock(player, network).getCountOf(iron) == 40, "crossing belt hid warehouse stock");
                try {
                    Warehouse.checkDispatchBounds(level, area, machine, address);
                    test.fail("layout check missed crossing belt");
                } catch (Warehouse.Refusal e) {
                    test.assertTrue(Warehouse.OUTSIDE.equals(e.getMessage()), "wrong crossing rejection");
                }
                test.assertTrue(!LogisticsWake.order(player, network, request, address), "packed for a crossing belt");
                test.assertTrue(barrel.getItem(0).getCount() == 40 && packager.heldBox.isEmpty(), "inventory changed");
                controller.beltLength = 3;
                controller.setSpeed(128);
                level.setBlock(machine.west(), Blocks.AIR.defaultBlockState(), 2);
                test.assertTrue(!LogisticsWake.order(player, network, request, "@offline"), "offline recipient");
                test.assertTrue(LogisticsWake.order(player, network, request, address), "missing port stopped native packing");
                test.assertTrue(connection.messages().contains("[物流唤醒] 已从临时唤醒的仓库提交取货订单"),
                    "wake order was not identified in chat");
                test.assertTrue(barrel.getItem(0).isEmpty() && PackageItem.hasOrderData(packager.heldBox)
                    && PackageItem.isFinal(packager.heldBox), "Create did not pack the order");
                test.assertTrue(LogisticsWake.stock(player, network).getCountOf(iron) == 0, "submitted order left stale stock");
                // Exercise the native launch boundary without simulating port animation or travel time.
                level.setBlock(machine.west(), portState, 2);
                var carrier = new TransportedItemStack(MiniPhantomItem.createLoaded(packager.heldBox));
                packager.heldBox = ItemStack.EMPTY;
                carrier.insertedAt = 0;
                AirCourierBeltHooks.alignCourierLaunchStack(controller, carrier);
                test.assertTrue(AirCourierBeltHooks.tryLaunchCourierAtEnd(controller, carrier, 2.6f), "handoff failed");
                checkChainRoute(test, level, machine.south(3), machine.west(), controller);
            } finally {
                connection.close();
            }
        }).thenSucceed();
    }

    private static void checkChainRoute(GameTestHelper test, ServerLevel level, BlockPos machine, BlockPos flightPort,
                                        BeltBlockEntity belt) {
        var link = machine.south();
        var senderPos = machine.above();
        var receiverPos = flightPort.above();
        var origin = senderPos.above(2);
        var destination = origin.north(3);
        level.setBlock(machine.east(), Blocks.BARREL.defaultBlockState(), 2);
        level.setBlock(machine, AllBlocks.PACKAGER.getDefaultState().setValue(PackagerBlock.FACING, Direction.WEST), 2);
        level.setBlock(link, AllBlocks.STOCK_LINK.getDefaultState().setValue(PackagerLinkBlock.FACE, AttachFace.WALL)
            .setValue(PackagerLinkBlock.FACING, Direction.SOUTH), 2);
        level.setBlock(senderPos, AllBlocks.PACKAGE_FROGPORT.getDefaultState(), 2);
        level.setBlock(receiverPos, AllBlocks.PACKAGE_FROGPORT.getDefaultState(), 2);
        level.setBlock(origin, AllBlocks.CHAIN_CONVEYOR.getDefaultState(), 2);
        level.setBlock(destination, AllBlocks.CHAIN_CONVEYOR.getDefaultState(), 2);
        var packager = (PackagerBlockEntity) level.getBlockEntity(machine);
        packager.targetInventory.findNewCapability();
        var outgoing = (ChainConveyorBlockEntity) level.getBlockEntity(origin);
        var incoming = (ChainConveyorBlockEntity) level.getBlockEntity(destination);
        outgoing.setSpeed(-128);
        incoming.setSpeed(-128);
        outgoing.connections.add(destination.subtract(origin));
        incoming.connections.add(origin.subtract(destination));
        var sender = (FrogportBlockEntity) level.getBlockEntity(senderPos);
        var receiver = (FrogportBlockEntity) level.getBlockEntity(receiverPos);
        sender.target = new ChainConveyorFrogportTarget(origin.subtract(senderPos), 180, (BlockPos) null, false);
        receiver.target = new ChainConveyorFrogportTarget(destination.subtract(receiverPos), 270, (BlockPos) null, false);
        receiver.addressFilter = "@*";
        receiver.target.register(receiver, level, receiverPos);
        var area = Warehouse.Area.at(GlobalPos.of(level.dimension(), link));
        Warehouse.checkDispatchBounds(level, area, machine, "@WakeTest");
        belt.beltLength = 9;
        try {
            Warehouse.checkDispatchBounds(level, area, machine, "@WakeTest");
            test.fail("chain bounds check missed the receiving port's crossing launch belt");
        } catch (Warehouse.Refusal e) {
            test.assertTrue(Warehouse.OUTSIDE.equals(e.getMessage()), "wrong launch belt boundary rejection");
        }
        belt.beltLength = 3;
        outgoing.connections.add(new BlockPos(16, 0, 0));
        try {
            Warehouse.checkDispatchBounds(level, area, machine, "@WakeTest");
            test.fail("accepted chain extending outside the warehouse");
        } catch (Warehouse.Refusal e) {
            test.assertTrue(Warehouse.OUTSIDE.equals(e.getMessage()), "wrong chain boundary rejection");
        }
    }

    @GameTest(template = "empty", timeoutTicks = 6000)
    public static void emptyDimensionTicksOnlyWokenWarehouse(GameTestHelper test) {
        var level = test.getLevel().getServer().getLevel(Level.NETHER);
        var access = (WarehouseTickAccess) level;
        var warehouse = new ChunkPos(3, 3);
        var other = new ChunkPos(4, 3);
        var inside = new CountingTicker(warehouse.getMiddleBlockPosition(100));
        var outside = new CountingTicker(other.getMiddleBlockPosition(100));
        var lateArrival = new CountingTicker(inside.position.above());
        var fixtureTicket = TicketType.create("logisticswake_test", java.util.Comparator.comparingLong(ChunkPos::toLong));
        test.startSequence().thenWaitUntil(() -> test.assertTrue(access.logisticswake$isDimensionIdle(), "Nether still ticking naturally"))
            .thenExecute(() -> {
                level.getChunkSource().addRegionTicket(fixtureTicket, warehouse, 2, warehouse);
            }).thenWaitUntil(() -> {
                test.assertTrue(level.shouldTickBlocksAt(warehouse.toLong()), "warehouse ticket has not reached block ticking");
                test.assertTrue(level.shouldTickBlocksAt(other.toLong()), "other chunk has not reached block ticking");
            }).thenExecute(() -> {
                level.addBlockEntityTicker(inside);
                level.addBlockEntityTicker(outside);
            }).thenExecuteAfter(3, () -> {
                test.assertTrue(inside.ticks == 0 && outside.ticks == 0, "paused dimension ticked blocks without wake");
                var login = TestPlayer.connect(test.getLevel());
                var network = java.util.UUID.randomUUID();
                var link = GlobalPos.of(level.dimension(), inside.position);
                Create.LOGISTICS.linkAdded(network, link, login.player().getUUID());
                test.assertTrue(!LogisticsWake.usesNative(login.player(), network), "idle dimension fell through to native");
                test.assertTrue(!LogisticsWake.open(login.player(), network), "first click should wake an idle dimension");
                test.assertTrue(login.messages().contains("[物流唤醒] 正在唤醒仓库，请稍后再次右键"), "missing cross-dimension wake notice");
                int outsideChecksAtWake = outside.removalChecks;
                test.runAfterDelay(2, () -> level.addBlockEntityTicker(lateArrival));
                test.runAfterDelay(5, () -> {
                    try (login) {
                        test.assertTrue(inside.ticks > 0, "woken warehouse did not tick");
                        test.assertTrue(lateArrival.ticks > 0, "new ticker did not join an already woken warehouse");
                        test.assertTrue(outside.ticks == 0, "wake ticked an unrelated chunk");
                        test.assertTrue(outside.removalChecks - outsideChecksAtWake <= 2,
                            "inactive tickers were scanned on every wake tick");
                        test.assertTrue(access.logisticswake$isDimensionIdle(), "wake reset the entire dimension idle timer");
                        test.succeed();
                    } finally {
                        inside.removed = true;
                        outside.removed = true;
                        lateArrival.removed = true;
                        Create.LOGISTICS.linkRemoved(network, link);
                        level.getChunkSource().removeRegionTicket(fixtureTicket, warehouse, 2, warehouse);
                    }
                });
            });
    }

    private static final class CountingTicker implements TickingBlockEntity {
        private final BlockPos position;
        private int ticks;
        private int removalChecks;
        private boolean removed;

        private CountingTicker(BlockPos position) { this.position = position; }
        @Override public void tick() { ticks++; }
        @Override public boolean isRemoved() {
            removalChecks++;
            return removed;
        }
        @Override public BlockPos getPos() { return position; }
        @Override public String getType() { return "logisticswake:counting"; }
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
            try (var login = TestPlayer.connect(level)) {
                Create.LOGISTICS.linkAdded(network, one, login.player().getUUID());
                Create.LOGISTICS.linkAdded(network, two, login.player().getUUID());
                test.assertTrue(LogisticsWake.usesNative(login.player(), network), "loaded channel did not use native logistics");
                test.assertTrue(LogisticsWake.open(login.player(), network), "loaded multi-warehouse channel was blocked");
                test.assertTrue(login.messages().stream().noneMatch(message -> message.startsWith("[物流唤醒]")),
                    "native open got a wake notice");
                Create.LOGISTICS.linkAdded(network, unloaded, login.player().getUUID());
                test.assertTrue(LogisticsWake.usesNative(login.player(), network), "unloaded secondary warehouse blocked native logistics");
            } finally {
                Create.LOGISTICS.linkRemoved(network, one);
                Create.LOGISTICS.linkRemoved(network, two);
                Create.LOGISTICS.linkRemoved(network, unloaded);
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

    @GameTest(template = "empty", timeoutTicks = 600)
    public static void remoteBlockTicking(GameTestHelper test) {
        var level = test.getLevel();
        var pos = new ChunkPos(137, -137);
        var key = new Warehouse.Area(level.dimension(), pos);
        var tickets = new WakeTickets(level.getServer(), () -> 16);
        tickets.acquire(key);
        test.succeedWhen(() -> {
            test.assertTrue(tickets.ready(key), "remote ticket did not reach block ticking");
            test.assertTrue(!level.isPositionEntityTicking(pos.getMiddleBlockPosition(64)), "unexpected entity ticking");
            tickets.release(key);
        });
    }

    @GameTest(template = "empty")
    public static void warehouseLimitAndSharedChunkTickets(GameTestHelper test) {
        var level = test.getLevel();
        var center = new ChunkPos(136, -136);
        var one = new Warehouse.Area(level.dimension(), center);
        var two = one.withSide(2);
        var three = one.withSide(3);
        test.assertTrue(two.chunks().count() == 4 && three.chunks().count() == 9, "wrong square sizes");
        var edge = new ChunkPos(center.x + 1, center.z + 1).getMiddleBlockPosition(90);
        test.assertTrue(two.check(edge).equals(edge), "2x2 rejected its east-south corner");
        try {
            one.check(edge);
            test.fail("1x1 accepted the same corner");
        } catch (Warehouse.Refusal e) {
            test.assertTrue(Warehouse.OUTSIDE.equals(e.getMessage()), "wrong boundary notice");
        }
        test.assertTrue(three.contains(new ChunkPos(center.x - 1, center.z - 1)), "3x3 was not centered");
        var firstLink = GlobalPos.of(level.dimension(), center.getMiddleBlockPosition(90));
        var nearbyLink = GlobalPos.of(level.dimension(), edge);
        var nearby = Warehouse.supplyBounds(java.util.Set.of(firstLink, nearbyLink));
        test.assertTrue(nearby.fits(nearby.anchor().withSide(2)), "neighboring suppliers should share a 2x2 warehouse");
        test.assertTrue(!nearby.fits(nearby.anchor()), "neighboring suppliers cannot fit in 1x1");
        var gapLink = GlobalPos.of(level.dimension(), new ChunkPos(center.x + 2, center.z).getMiddleBlockPosition(90));
        var acrossGap = Warehouse.supplyBounds(java.util.Set.of(firstLink, gapLink));
        test.assertTrue(!acrossGap.fits(acrossGap.anchor().withSide(2)), "2x2 accepted suppliers separated by a chunk");
        test.assertTrue(acrossGap.fits(acrossGap.anchor().withSide(3)), "3x3 rejected separated suppliers within range");
        var bounds = new com.simibubi.create.api.packager.InventoryIdentifier.Bounds(
            net.minecraft.world.level.levelgen.structure.BoundingBox.fromCorners(center.getMiddleBlockPosition(90), edge));
        Warehouse.checkInventoryBounds(two, bounds);
        try {
            Warehouse.checkInventoryBounds(one, bounds);
            test.fail("accepted a vault extending beyond its wake area");
        } catch (Warehouse.Refusal e) {
            test.assertTrue(Warehouse.OUTSIDE.equals(e.getMessage()), "wrong storage boundary notice");
        }

        var cap = new java.util.concurrent.atomic.AtomicInteger(3);
        var tickets = new WakeTickets(level.getServer(), cap::get);
        var second = new Warehouse.Area(level.dimension(), new ChunkPos(center.x + 3, center.z), 2);
        var third = new Warehouse.Area(level.dimension(), new ChunkPos(center.x + 6, center.z), 2);
        var overlapping = new Warehouse.Area(level.dimension(), new ChunkPos(center.x + 1, center.z), 2);
        test.assertTrue(tickets.acquire(two) && tickets.acquire(second) && tickets.acquire(third), "2x2 areas do not fit");
        test.assertTrue(tickets.warehouses() == 3 && tickets.chunks() == 12, "limit measured chunks instead of warehouses");
        test.assertTrue(tickets.resolve(one, 3).equals(two), "active warehouse changed size");
        test.assertTrue(!tickets.acquire(overlapping) && tickets.chunks() == 12, "fourth warehouse exceeded limit");
        cap.set(4);
        test.assertTrue(tickets.acquire(overlapping) && tickets.chunks() == 14, "overlap did not share tickets");
        tickets.release(two);
        test.assertTrue(tickets.warehouses() == 3 && tickets.chunks() == 12, "shared chunks released too soon");
        tickets.release(overlapping);
        tickets.release(second);
        tickets.release(third);
        test.assertTrue(tickets.warehouses() == 0 && tickets.chunks() == 0, "tickets leaked");

        var dispatcher = level.getServer().getCommands().getDispatcher();
        var owner = level.getServer().createCommandSourceStack();
        for (String key : List.of("cooldownSeconds", "maxHoldSeconds", "maxWarehouses", "wakeChunkSide", "idleReleaseSeconds")) {
            int value = switch (key) {
                case "cooldownSeconds" -> 60;
                case "maxHoldSeconds" -> 300;
                case "maxWarehouses" -> 3;
                case "idleReleaseSeconds" -> 30;
                default -> 1;
            };
            try {
                test.assertTrue(dispatcher.execute("logisticswake config " + key + " " + value, owner) == 1,
                    "could not apply " + key);
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
                test.fail(e.getMessage());
            }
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
