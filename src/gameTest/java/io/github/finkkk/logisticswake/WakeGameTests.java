package io.github.finkkk.logisticswake;

import com.yision.phantom.content.logistics.tunablePortableTicker.*;
import com.yision.phantom.logistics.courier.AirCourierBeltHooks;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.kinetics.belt.*;
import com.simibubi.create.content.kinetics.belt.transport.TransportedItemStack;
import com.yision.phantom.item.miniphantom.MiniPhantomItem;
import com.simibubi.create.Create;
import com.simibubi.create.content.logistics.BigItemStack;
import com.simibubi.create.content.logistics.box.PackageItem;
import com.simibubi.create.content.logistics.funnel.FunnelBlock;
import com.simibubi.create.content.logistics.packager.*;
import com.simibubi.create.content.logistics.packagerLink.PackagerLinkBlock;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import com.yision.phantom.block.phantomport.PhantomPortBlock;
import net.minecraft.core.*;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.state.properties.AttachFace;
import java.util.List;
import net.minecraft.gametest.framework.*;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.neoforge.gametest.*;

@GameTestHolder("logisticswake")
@PrefixGameTestTemplate(false)
public final class WakeGameTests {
    @GameTest(template = "empty", timeoutTicks = 600)
    public static void isolatedWarehouse(GameTestHelper test) {
        var level = test.getLevel();
        var pos = new ChunkPos(142, -142);
        var key = new Warehouse.Area(level.dimension(), pos);
        var tickets = new LogisticsWake.Tickets(level.getServer());
        tickets.acquire(key);
        test.succeedWhen(() -> {
            test.assertTrue(tickets.ready(key), "waiting for warehouse");
            try {
                var machine = pos.getMiddleBlockPosition(110);
                var link = machine.above();
                var start = machine.west(2).below();
                level.setBlock(machine.east(), Blocks.BARREL.defaultBlockState(), 2);
                level.setBlock(machine, AllBlocks.PACKAGER.getDefaultState().setValue(PackagerBlock.FACING, Direction.WEST), 2);
                level.setBlock(link, AllBlocks.STOCK_LINK.getDefaultState().setValue(PackagerLinkBlock.FACE, AttachFace.FLOOR), 2);
                level.setBlock(machine.west(), com.yision.phantom.registry.AllBlocks.PHANTOMPORT.getDefaultState()
                    .setValue(PhantomPortBlock.FACING, Direction.WEST), 2);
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
                var barrel = (BarrelBlockEntity) level.getBlockEntity(machine.east());
                var iron = new ItemStack(Items.IRON_INGOT);
                barrel.setItem(0, iron.copyWithCount(40));
                var route = Warehouse.inspect(level, link);
                test.assertTrue(route.input().equals(machine.east()) && route.end().equals(start.west(2)), "wrong route");
                var orders = new Orders(level, List.of(route));
                test.assertTrue(orders.stock.getCountOf(iron) == 40, "wrong stock");
                try {
                    orders.prepare(PackageOrderWithCrafts.simple(List.of(new BigItemStack(iron, 32), new BigItemStack(iron, 32))));
                    test.fail("accepted incomplete order");
                } catch (Warehouse.Refusal e) {
                    test.assertTrue(Orders.SHORT.equals(e.getMessage()), "wrong rejection");
                }
                test.assertTrue(barrel.getItem(0).getCount() == 40 && packager.heldBox.isEmpty(), "inventory changed");
                var controller = (BeltBlockEntity) level.getBlockEntity(start);
                controller.beltLength = 9;
                try {
                    new Orders(level, List.of(route));
                    test.fail("accepted crossing belt");
                } catch (Warehouse.Refusal e) {
                    test.assertTrue(Warehouse.OUTSIDE.equals(e.getMessage()), "wrong crossing rejection");
                }
                controller.beltLength = 3;
                var server = level.getServer();
                var profile = new com.mojang.authlib.GameProfile(java.util.UUID.randomUUID(), "WakeTest");
                var cookie = net.minecraft.server.network.CommonListenerCookie.createInitial(profile, false);
                var player = new net.minecraft.server.level.ServerPlayer(server, level, profile, cookie.clientInformation());
                var connection = new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND);
                var channel = new io.netty.channel.embedded.EmbeddedChannel(connection);
                net.neoforged.neoforge.network.registration.NetworkRegistry.configureMockConnection(connection);
                server.getPlayerList().placeNewPlayer(connection, player, cookie);
                try {
                    Create.LOGISTICS.linkAdded(route.network(), route.link(), player.getUUID());
                    server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),
                        "logisticswake register " + link.getX() + " " + link.getY() + " " + link.getZ());
                    test.assertTrue(LogisticsWake.open(player, route.network()), "registered warehouse failed to open");
                    var request = PackageOrderWithCrafts.simple(List.of(new BigItemStack(iron, 40)));
                    test.assertTrue(!LogisticsWake.order(player, route.network(), request, "@offline"), "offline recipient");
                    test.assertTrue(LogisticsWake.order(player, route.network(), request, "@" + player.getGameProfile().getName()),
                        "server rejected a complete order");
                    test.assertTrue(barrel.getItem(0).isEmpty() && PackageItem.hasOrderData(packager.heldBox)
                        && PackageItem.isFinal(packager.heldBox), "Create did not pack the order");
                    // Exercise the native launch boundary without simulating port animation or travel time.
                    var carrier = new TransportedItemStack(MiniPhantomItem.createLoaded(packager.heldBox));
                    packager.heldBox = ItemStack.EMPTY;
                    carrier.insertedAt = 0;
                    AirCourierBeltHooks.alignCourierLaunchStack(controller, carrier);
                    test.assertTrue(AirCourierBeltHooks.tryLaunchCourierAtEnd(controller, carrier, 2.6f), "handoff failed");
                } finally {
                    server.getPlayerList().remove(player);
                    channel.finishAndReleaseAll();
                }
            } finally {
                tickets.release(key);
            }
        });
    }

    @GameTest(template = "empty", timeoutTicks = 600)
    public static void remoteBlockTicking(GameTestHelper test) {
        var level = test.getLevel();
        var pos = new ChunkPos(137, -137);
        var key = new Warehouse.Area(level.dimension(), pos);
        var tickets = new LogisticsWake.Tickets(level.getServer());
        tickets.acquire(key);
        test.succeedWhen(() -> {
            test.assertTrue(tickets.ready(key), "remote ticket did not reach block ticking");
            test.assertTrue(!level.isPositionEntityTicking(pos.getMiddleBlockPosition(64)), "unexpected entity ticking");
            tickets.release(key);
        });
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
