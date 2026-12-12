package dev.automodsync.smoke;

import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.registries.DeferredRegister;

@Mod(value = "automodsync", dist = Dist.DEDICATED_SERVER)
public final class SmokeRegistration {
    public SmokeRegistration(IEventBus bus) {
        var functions = DeferredRegister.create(Registries.TEST_FUNCTION, "automodsync");
        functions.register("signed_catalog", () -> ServerSmoke::signedCatalog);
        functions.register(bus);
    }

    static void check(GameTestHelper helper, boolean condition, String message) {
        helper.assertTrue(condition, Component.literal(message));
    }
}
