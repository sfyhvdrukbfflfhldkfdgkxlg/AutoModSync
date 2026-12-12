package dev.automodsync.mixin;

import dev.automodsync.client.ClientHooks;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.TransferState;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Cancel before vanilla starts its connection thread. The approved call re-enters exactly once. */
@Mixin(value=ConnectScreen.class, remap=false)
abstract class ConnectScreenMixin {
    @Inject(method="startConnecting",at=@At("HEAD"),cancellable=true,remap=false)
    private static void automodsync$beforeJoin(Screen parent, Minecraft mc, ServerAddress address,
                                              ServerData server, boolean quickPlay, TransferState transfer,
                                              CallbackInfo ci) {
        if (ClientHooks.intercept(parent,mc,address,server,quickPlay,transfer)) ci.cancel();
    }
}
