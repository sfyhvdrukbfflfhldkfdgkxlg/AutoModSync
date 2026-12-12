package dev.automodsync.client;

import dev.automodsync.transfer.SyncJob;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.*;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.TransferState;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.concurrent.*;
import java.util.function.Consumer;

@EventBusSubscriber(modid="automodsync",value=Dist.CLIENT)
public final class ClientHooks {
    private ClientHooks() {}
    private static final ExecutorService IO=Executors.newFixedThreadPool(2,
            Thread.ofPlatform().daemon().name("AutoModSync-client-",0).factory());
    private static boolean bootHandled, restartRequired;
    private static ServerData pass;
    private static Attempt pending;
    private static Future<?> probe;
    private static CompletableFuture<Boot> boot;
    private record Boot(ClientConfig.Rejoin target, String restart) {}
    static final class Attempt {
        final Screen parent, origin;
        final ServerAddress address;
        final ServerData data;
        final boolean quick;
        final long started=System.nanoTime();
        Attempt(Screen parent,Screen origin,ServerAddress address,ServerData data,boolean quick) {
            this.parent=parent; this.origin=origin; this.address=address; this.data=data; this.quick=quick;
        }
        void connect() {
            Minecraft mc=Minecraft.getInstance();
            pass=data;
            try { ConnectScreen.startConnecting(parent,mc,address,data,quick,null); }
            finally { pass=null; }
        }
    }
    static Path game() { return FMLPaths.GAMEDIR.get().toAbsolutePath().normalize(); }

    static <T> Future<?> worker(Callable<T> task, Consumer<T> done, Consumer<Throwable> failed) {
        Minecraft mc=Minecraft.getInstance();
        return IO.submit(() -> {
            try {
                T value=task.call();
                mc.execute(() -> done.accept(value));
            } catch (Exception e) { mc.execute(() -> failed.accept(e)); }
        });
    }
    static void restart() { restartRequired=true; }

    private static CompletableFuture<Boot> startup() {
        if (boot==null) boot=CompletableFuture.supplyAsync(() -> {
            try {
                Path dir=game();
                ClientConfig c=ClientConfig.load(dir);
                if (SyncJob.recover(dir)) {
                    ClientConfig.consume(dir);
                    return new Boot(null,"recovered");
                }
                ClientConfig.Rejoin target=ClientConfig.consume(dir);
                if (c.rollbackOnNextLaunch) {
                    c.rollbackOnNextLaunch=false;
                    c.save(dir);
                    SyncJob.rollback(dir,c.allowDeferred);
                    return new Boot(null,"rolled_back");
                }
                if (target!=null && c.enabled && c.autoReconnect
                        && target.fingerprint().equalsIgnoreCase(c.trustedServers.get(target.address())))
                    return new Boot(target,null);
                return new Boot(null,null);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new CompletionException(e); }
              catch (IOException e) { throw new CompletionException(e); }
        },IO);
        return boot;
    }

    @SubscribeEvent
    public static void tick(ClientTickEvent.Post event) {
        Minecraft mc=Minecraft.getInstance();
        if (pending!=null && pending.origin!=mc.screen) {
            pending=null;
            if (probe!=null) probe.cancel(true);
        }
        if (bootHandled || !startup().isDone() || !(mc.screen instanceof TitleScreen title)
                || mc.getOverlay()!=null || mc.level!=null) return;
        bootHandled=true;
        Boot b;
        try { b=boot.join(); }
        catch (CompletionException error) {
            mc.setScreen(SyncScreen.error(title,error,() -> { boot=null; bootHandled=false; mc.setScreen(title); }));
            return;
        }
        if (b.restart!=null) {
            restartRequired=true;
            mc.setScreen(SyncScreen.restart(title,b.restart));
        } else if (b.target!=null) {
            var server=new ServerData(b.target.name(),b.target.address(),ServerData.Type.OTHER);
            ConnectScreen.startConnecting(title,mc,ServerAddress.parseString(server.ip),server,false,null);
        }
    }

    @SubscribeEvent
    public static void progress(ScreenEvent.Render.Post event) {
        if (pending!=null && System.nanoTime()-pending.started>500_000_000L) {
            var mc=Minecraft.getInstance();
            event.getGuiGraphics().drawCenteredString(mc.font,Component.translatable("ams.probing"),
                    event.getScreen().width/2,5,0xff9fe3dc);
        }
    }

    /** Server-driven transfers keep their existing cookies and never trigger unsolicited web probes. */
    public static boolean intercept(Screen parent,Minecraft mc,ServerAddress address,ServerData server,
                                    boolean quick,TransferState transfer) {
        if (pass==server || transfer!=null || !mc.isSameThread()) return false;
        bootHandled=true;
        if (restartRequired) { mc.setScreen(SyncScreen.restart(parent,"done")); return true; }
        if (pending!=null && probe!=null) probe.cancel(true);
        Attempt attempt=new Attempt(parent,mc.screen,address,server,quick);
        boolean explicit=Screen.hasShiftDown();
        pending=attempt;
        var loaded=new HashMap<String,String>();
        ModList.get().getMods().forEach(mod -> loaded.put(mod.getModId(),mod.getVersion().toString()));
        var initialized=startup();
        probe=worker(() -> {
            Boot b=initialized.get();
            return b.restart!=null ? null : Preflight.check(game(),address.getHost(),address.getPort(),loaded);
        },review -> {
            if (pending!=attempt || mc.screen!=attempt.origin) return;
            pending=null;
            if (initialized.join().restart!=null) {
                restartRequired=true;
                mc.setScreen(SyncScreen.restart(parent,initialized.join().restart));
            } else if (review==null || !review.needsReview(explicit)) attempt.connect();
            else mc.setScreen(new SyncScreen(attempt,review));
        },error -> {
            if (pending!=attempt || mc.screen!=attempt.origin) return;
            pending=null;
            mc.setScreen(SyncScreen.error(parent,error,() -> {
                if (initialized.isCompletedExceptionally()) boot=null;
                mc.setScreen(parent);
                ConnectScreen.startConnecting(parent,mc,address,server,quick,null);
            }));
        });
        return true;
    }
}

