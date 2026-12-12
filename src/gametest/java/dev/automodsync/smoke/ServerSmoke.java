package dev.automodsync.smoke;

import dev.automodsync.Protocol;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** Dedicated GameTest profile only. Uses the real FML event bus, command dispatcher, and listener. */
@GameTestHolder("automodsync")
@PrefixGameTestTemplate(false)
public final class ServerSmoke {
    // GameTestServer can run thousands of ticks/second. Bound I/O by wall time independently.
    @GameTest(template="smoke",templateNamespace="automodsync",timeoutTicks=100000)
    public static void signedCatalog(GameTestHelper helper) {
        var server=helper.getLevel().getServer();
        var dispatcher=server.getCommands().getDispatcher();
        var node=dispatcher.getRoot().getChild("automodsync");
        helper.assertTrue(node!=null,"Missing /automodsync root");
        for (String name : List.of("reload","scan","status","list","whitelist","blacklist","info"))
            helper.assertTrue(node.getChild(name)!=null,"Missing command "+name);
        var source=server.createCommandSourceStack();
        var suggestions=dispatcher.getCompletionSuggestions(dispatcher.parse("automodsync wh",source));
        server.getCommands().performPrefixedCommand(source,"automodsync status");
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
            helper.assertTrue(http.isDone() && suggestions.isDone(),"Awaiting HTTP and Brigadier");
            helper.assertTrue(suggestions.join().getList().stream().anyMatch(s -> s.getText().equals("whitelist")),
                    "Tab completion failed");
            helper.assertTrue(http.join().manifest().files().isEmpty(),"Default catalog must deny distribution");
        });
    }
}
