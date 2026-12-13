package dev.automodsync.smoke;

import com.mojang.brigadier.CommandDispatcher;
import dev.automodsync.Protocol;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.gametest.framework.GameTestHelper;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static dev.automodsync.smoke.SmokeRegistration.check;

/** Dedicated GameTest profile only. Uses the real FML event bus, command dispatcher, and listener. */
@EventBusSubscriber(modid = "automodsync", value = Dist.DEDICATED_SERVER)
public final class ServerSmoke {
    // Keep the registered dispatcher directly. Minecraft 26.4 no longer exposes it via Commands.
    private static volatile CommandDispatcher<CommandSourceStack> registered;

    @SubscribeEvent
    public static void onCommands(RegisterCommandsEvent event) {
        registered = event.getDispatcher();
    }

    public static void signedCatalog(GameTestHelper helper) {
        var server=helper.getLevel().getServer();
        var dispatcher=registered;
        check(helper, dispatcher!=null, "Missing RegisterCommandsEvent");
        var node=dispatcher.getRoot().getChild("automodsync");
        check(helper, node!=null,"Missing /automodsync root");
        for (String name : List.of("reload","scan","status","list","whitelist","blacklist","info"))
            check(helper, node.getChild(name)!=null,"Missing command "+name);
        var source=server.createCommandSourceStack();
        var suggestions=dispatcher.getCompletionSuggestions(dispatcher.parse("automodsync wh",source));
        String add="automodsync whitelist add ";
        var bulk=dispatcher.parse(add+"*",source);
        check(helper, !bulk.getReader().canRead() && bulk.getContext().getCommand()!=null,
                "Cannot parse /automodsync whitelist add *");
        var denied=dispatcher.parse("automodsync blacklist add *",source);
        check(helper, denied.getReader().canRead() || denied.getContext().getCommand()==null,
                "Wildcard must be restricted to whitelist add");
        var bulkSuggestions=dispatcher.getCompletionSuggestions(dispatcher.parse(add,source));
        server.getCommands().performPrefixedCommand(source,"automodsync status");
        // GameTestServer can run thousands of ticks/second. Bound I/O by wall time independently.
        var http=CompletableFuture.supplyAsync(() -> {
            try (var client=HttpClient.newHttpClient()) {
                var req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:38566"+Protocol.PREFIX+"manifest"))
                        .timeout(Duration.ofSeconds(4)).build();
                for (int attempt=0;attempt<50;attempt++) {
                    try {
                        var res=client.send(req,HttpResponse.BodyHandlers.ofByteArray());
                        if (res.statusCode()==200) return Protocol.verify(res.body(),null,System.currentTimeMillis());
                        if (res.statusCode()!=503) throw new IllegalStateException("HTTP "+res.statusCode());
                    } catch (java.net.ConnectException starting) {
                        if (attempt==49) throw starting;
                    }
                    Thread.sleep(100);
                }
                throw new IllegalStateException("Sync service did not start");
            } catch (Exception error) { throw new CompletionException(error); }
        }).orTimeout(15,java.util.concurrent.TimeUnit.SECONDS);
        helper.succeedWhen(() -> {
            check(helper, http.isDone() && suggestions.isDone() && bulkSuggestions.isDone(),"Awaiting HTTP and Brigadier");
            check(helper, suggestions.join().getList().stream().anyMatch(s -> s.getText().equals("whitelist")),
                    "Tab completion failed");
            check(helper, bulkSuggestions.join().getList().stream().anyMatch(s -> s.getText().equals("*")),
                    "Missing wildcard completion");
            check(helper, http.join().manifest().files().isEmpty(),"Default catalog must deny distribution");
        });
    }
}
