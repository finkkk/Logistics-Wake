package io.github.finkkk.logisticswake;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

/** 注册玩家的唤醒命令，以及管理员的查看和在线配置命令。 */
final class WakeCommands {
    private WakeCommands() {}

    static void register(RegisterCommandsEvent event) {
        var root = literal("logisticswake");
        root.then(literal("wake").requires(source -> source.getEntity() instanceof ServerPlayer)
            .then(argument("session", UuidArgument.uuid()).executes(ctx -> {
                var player = ctx.getSource().getPlayerOrException();
                return LogisticsWake.wakeFromChat(player, UuidArgument.getUuid(ctx, "session")) ? 1 : 0;
            })));
        root.then(literal("status").requires(source -> source.hasPermission(2)).executes(ctx -> {
            ctx.getSource().sendSuccess(() -> Component.literal(LogisticsWake.statusLine()), false);
            return 1;
        }));
        var config = literal("config").requires(source -> source.hasPermission(2)).executes(ctx -> {
            for (var option : LogisticsWake.settings().entries()) {
                ctx.getSource().sendSuccess(() -> LogisticsWake.wakeMessage(option.key() + " = " + option.get()), false);
            }
            return 1;
        });
        for (var option : LogisticsWake.settings().entries()) {
            config.then(literal(option.key()).executes(ctx -> {
                ctx.getSource().sendSuccess(() -> LogisticsWake.wakeMessage(option.key() + " = " + option.get()), false);
                return 1;
            }).then(argument("value", IntegerArgumentType.integer(option.min(), option.max())).executes(ctx -> {
                int value = IntegerArgumentType.getInteger(ctx, "value");
                option.value().set(value);
                LogisticsWake.settings().spec().save();
                ctx.getSource().sendSuccess(
                    () -> LogisticsWake.wakeMessage(option.key() + " = " + value + "，已即时应用"), true);
                return 1;
            })));
        }
        root.then(config);
        event.getDispatcher().register(root);
    }
}
