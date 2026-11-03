package net.sleepmenu;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.TitleScreen;

public class ConfigNoticeClientTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        context.runOnClient(client -> {
            if (SleepMenuModMenuIntegration.hasCompatibleClothConfig()) {
                throw new AssertionError("This test requires missing or pre-26.4 Cloth Config");
            }
            var parent = new TitleScreen();
            var screen = new SleepMenuModMenuIntegration().getModConfigScreenFactory().create(parent);
            if (!(screen instanceof AlertScreen)) {
                throw new AssertionError("Missing or old Cloth Config must show a notice");
            }
            client.setScreenAndShow(screen);
        });
        context.waitTicks(5);
        context.runOnClient(client -> {
            System.out.println("SleepMenu config notice rendered successfully; Cloth Config loaded: "
                + FabricLoader.getInstance().isModLoaded("cloth-config"));
        });
        context.setScreen(TitleScreen::new);
    }
}
