package net.sleepmenu;

import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionEvents;
import net.fabricmc.fabric.api.permission.v1.PermissionNode;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

public class CommandPermissionTests {
    @GameTest
    public void preservesCommandAccess(GameTestHelper helper) throws Exception {
        var level = helper.getLevel();
        var server = level.getServer();
        var players = server.getPlayerList();
        var player = helper.makeMockServerPlayerInLevel();
        NameAndId profile = player.nameAndId();
        var uuid = player.getUUID();
        var config = FabricLoader.getInstance().getConfigDir().resolve("sleepmenu.json");
        String original = Files.readString(config);
        Map<String, Boolean> decisions = new HashMap<>();
        PermissionEvents.ON_REQUEST.register(new PermissionEvents.OnRequest() {
            @Override
            public <T> T handlePermissionRequest(PermissionContext context, PermissionNode<T> node) {
                Boolean decision = decisions.get(node.key().toString());
                return uuid.equals(context.uuid()) && decision != null ? node.cast(decision) : null;
            }
        });

        var console = server.createCommandSourceStack();
        BlockPos bed = helper.absolutePos(new BlockPos(1, 1, 1));
        level.setBlockAndUpdate(bed, Blocks.BED.red().defaultBlockState());
        player.snapTo(Vec3.atBottomCenterOf(bed.above()));
        try {
            Files.writeString(config, """
                {"cooldownTicks":0,"antiSpamWindowTicks":0,"noLuckPermsAccess":"OP_ONLY"}
                """);
            helper.assertTrue(run(console, "sleepmenu reload") == 1, "Console may reload");
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu reload") == 0, "Non-operator cannot reload");
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu open") == 0, "OP_ONLY denies opening");
            int before = run(console, "time query time");
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu set night") == 0, "OP_ONLY denies setting time");
            helper.assertTrue(run(console, "time query time") == before, "Denied command leaves time unchanged");

            decisions.put("sleepmenu:use", true);
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu open") == 1, "Provider grants menu access");
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu set night") == 0, "Menu grant alone does not grant time changes");
            decisions.put("sleepmenu:time.night", true);
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu set night") == 1, "Provider grants the specific action");
            helper.assertTrue(run(console, "time query time") == 13000, "Authorized action changes the time");

            players.op(profile, Optional.of(LevelBasedPermissionSet.GAMEMASTER), Optional.empty());
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu reload") == 1, "Operator may reload");
            decisions.clear();
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu set day") == 1, "OP_ONLY permits the operator fallback");
            decisions.put("sleepmenu:time.night", false);
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu set night") == 0, "Explicit denial overrides operator fallback");
            helper.assertTrue(run(console, "time query time") == 1000, "Denied action leaves the previous time intact");
            run(console, "weather clear");
            decisions.put("sleepmenu:weather.rain", false);
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu set rain") == 0, "Explicit weather denial is enforced");
            helper.assertFalse(server.getWeatherData().isRaining(), "Denied action leaves weather clear");
            decisions.put("sleepmenu:weather.rain", true);
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu set rain") == 1, "Provider grants the weather action");
            helper.assertTrue(server.getWeatherData().isRaining(), "Authorized action starts rain");

            players.deop(profile);
            decisions.clear();
            Files.writeString(config, """
                {"cooldownTicks":0,"antiSpamWindowTicks":0,"noLuckPermsAccess":"EVERYONE"}
                """);
            helper.assertTrue(run(console, "sleepmenu reload") == 1, "Console may apply EVERYONE fallback");
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu set noon") == 1, "EVERYONE permits an ordinary player");
            decisions.put("sleepmenu:use", false);
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu open") == 0, "Explicit denial overrides EVERYONE fallback");

            Files.writeString(config, """
                {"cooldownTicks":0,"antiSpamWindowTicks":0,"allowStrawBed":true,"destroyStrawBedOnUse":true}
                """);
            helper.assertTrue(run(console, "sleepmenu reload") == 1, "Straw bed settings reload");
            level.setBlockAndUpdate(bed, Blocks.STRAW_BED.defaultBlockState());
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu set night") == 0, "Denied straw bed action");
            helper.assertTrue(level.getBlockState(bed).is(Blocks.STRAW_BED), "Denied action preserves the straw bed");
            decisions.clear();
            helper.assertTrue(run(player.createCommandSourceStack(), "sleepmenu set night") == 1, "Straw bed supports authorized actions");
            helper.assertTrue(level.getBlockState(bed).isAir(), "Successful action consumes the straw bed");
        } finally {
            decisions.clear();
            players.deop(profile);
            players.remove(player);
            Files.writeString(config, original);
            run(console, "sleepmenu reload");
        }
        helper.succeed();
    }

    private static int run(CommandSourceStack source, String command) {
        int[] result = {0};
        source.getServer().getCommands().performPrefixedCommand(source.withCallback((success, value) -> {
            if (success) {
                result[0] = value;
            }
        }), command);
        return result[0];
    }
}
