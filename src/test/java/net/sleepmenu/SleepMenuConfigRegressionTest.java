package net.sleepmenu;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

public final class SleepMenuConfigRegressionTest {
    @Test
    void preservesConfigFilesAndRejectsInvalidSettings() throws Exception {
        Path directory = Files.createTempDirectory("sleepmenu-config-test-");
        Path path = directory.resolve("sleepmenu.json");
        try {
            SleepMenuMod.SleepMenuConfig defaults = SleepMenuMod.SleepMenuConfig.load(path);
            require(defaults.cooldownTicks == 400, "Missing config should use defaults");
            require(Files.exists(path), "Missing config should be created");

            String valid = "{\n// Keep this comment\n\"noLuckPermsAccess\":\"OP_ONLY\","
                + "\"allowStrawBed\":true,\"cooldownTicks\":-5,\"timeChangeLimit\":0}";
            Files.writeString(path, valid);
            SleepMenuMod.SleepMenuConfig loaded = SleepMenuMod.SleepMenuConfig.load(path);
            require(loaded.noLuckPermsAccessMode == SleepMenuMod.NoLuckPermsAccessMode.OP_ONLY,
                "Operator access must be preserved");
            require(loaded.allowStrawBed, "Straw bed setting should load");
            require(loaded.cooldownTicks == 0, "Negative cooldown should normalize");
            require(loaded.timeChangeLimit == 0, "Disabled limit should remain disabled");
            require(valid.equals(Files.readString(path)), "Loading must preserve the original file");

            for (String invalid : new String[] {"{broken", "null", "", "[]", "{\"cooldownTicks\":\"invalid\"}"}) {
                Files.writeString(path, invalid);
                try {
                    SleepMenuMod.SleepMenuConfig.load(path);
                    throw new AssertionError("Invalid config must be rejected: " + invalid);
                } catch (IllegalStateException expected) {
                    require(invalid.equals(Files.readString(path)), "Invalid config must not be overwritten");
                    require(loaded.noLuckPermsAccessMode == SleepMenuMod.NoLuckPermsAccessMode.OP_ONLY,
                        "A failed load must not mutate the previous settings");
                }
            }

            try {
                SleepMenuMod.SleepMenuConfig.load(directory);
                throw new AssertionError("Unreadable config must be rejected");
            } catch (IllegalStateException expected) {
                require(Files.isDirectory(directory), "Read failure must leave the path untouched");
            }
        } finally {
            Files.deleteIfExists(path);
            Files.deleteIfExists(directory);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
