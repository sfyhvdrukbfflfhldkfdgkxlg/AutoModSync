package dev.automodsync.server;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;

import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

@EventBusSubscriber(modid = "automodsync", value = Dist.DEDICATED_SERVER)
public final class ServerHooks {
    private static final System.Logger LOG = System.getLogger("AutoModSync");
    private static volatile Session active;

    private ServerHooks() {}

    @FunctionalInterface
    private interface Operation {
        List<String> run(SyncServer server) throws Exception;
    }

    private static final class Session {
        final SyncServer sync = new SyncServer(FMLPaths.CONFIGDIR.get().resolve("automodsync"), FMLPaths.MODSDIR.get());
        final ScheduledThreadPoolExecutor control = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("AutoModSync-control").factory());

        void run(Operation operation, CommandSourceStack source) {
            try {
                List<String> lines = operation.run(sync);
                if (source != null) {
                    source.getServer().execute(() -> lines.forEach(line ->
                        source.sendSuccess(() -> Component.literal(line), false)));
                }
            } catch (Exception problem) {
                LOG.log(System.Logger.Level.ERROR, "AutoModSync operation failed", problem);
                if (source != null) {
                    source.getServer().execute(() -> source.sendFailure(Component.literal("AutoModSync: " + problem)));
                }
            }
        }
    }

    @SubscribeEvent
    public static void start(ServerStartedEvent event) {
        Session session = new Session();
        active = session;
        session.control.execute(() -> session.run(s -> { s.reload(); return List.of(); }, null));
        session.control.scheduleWithFixedDelay(() -> session.run(s -> { s.poll(System.nanoTime()); return List.of(); }, null),
            5, 5, TimeUnit.SECONDS);
    }

    @SubscribeEvent
    public static void stop(ServerStoppingEvent event) {
        Session session = active;
        active = null;
        if (session != null) {
            session.control.execute(session.sync::close);
            session.control.shutdown();
        }
    }

    private static int queue(CommandContext<CommandSourceStack> ctx, Operation operation) {
        Session session = active;
        if (session == null) {
            ctx.getSource().sendFailure(Component.literal("AutoModSync is not running"));
            return 0;
        }
        CommandSourceStack source = ctx.getSource();
        session.control.execute(() -> session.run(operation, source));
        return 1;
    }

    private static RequiredArgumentBuilder<CommandSourceStack, String> modId() {
        return argument("modid", StringArgumentType.word()).suggests((ctx, builder) -> {
            Session session = active;
            List<String> ids = session == null ? List.of() : session.sync.ids();
            return SharedSuggestionProvider.suggest(ids, builder);
        });
    }

    @SubscribeEvent
    public static void commands(RegisterCommandsEvent event) {
        var root = literal("automodsync").requires(source -> source.hasPermission(4))
            .then(literal("reload").executes(ctx -> queue(ctx, server -> {
                server.reload();
                return List.of(server.status());
            })))
            .then(literal("scan").executes(ctx -> queue(ctx, server -> {
                server.scan();
                return List.of(server.status());
            })))
            .then(literal("status").executes(ctx -> queue(ctx, server -> List.of(server.status()))))
            .then(literal("list").executes(ctx -> queue(ctx, server -> server.list(1)))
                .then(argument("page", IntegerArgumentType.integer(1))
                    .suggests((ctx, builder) -> {
                        Session session = active;
                        int pages = session == null ? 1 : session.sync.pages();
                        return SharedSuggestionProvider.suggest(IntStream.rangeClosed(1, pages)
                            .mapToObj(n -> String.valueOf(n)).toList(), builder);
                    })
                    .executes(ctx -> queue(ctx, server -> server.list(IntegerArgumentType.getInteger(ctx, "page"))))))
            .then(literal("info").then(modId().executes(ctx -> queue(ctx, server ->
                List.of(server.info(StringArgumentType.getString(ctx, "modid")))))));
        for (String list : List.of("whitelist", "blacklist")) {
            root.then(literal(list).then(literal("add").then(modId().executes(ctx -> queue(ctx, server -> {
                String id = StringArgumentType.getString(ctx, "modid");
                server.add(list, id);
                return List.of(list + " + " + id, server.info(id), server.status());
            })))));
        }
        event.getDispatcher().register(root);
    }
}
