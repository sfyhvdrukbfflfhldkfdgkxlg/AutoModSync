package dev.automodsync.smoke;

import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

@GameTestHolder("automodsync")
@PrefixGameTestTemplate(false)
public final class SmokeRegistration {
    @GameTest(template = "smoke", timeoutTicks = 100000)
    public static void signedCatalog(GameTestHelper helper) {
        ServerSmoke.signedCatalog(helper);
    }

    static void check(GameTestHelper helper, boolean condition, String message) {
        helper.assertTrue(condition, message);
    }
}
