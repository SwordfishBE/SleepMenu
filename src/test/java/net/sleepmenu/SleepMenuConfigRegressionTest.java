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
                + "\"allowStrawBed\":true,\"destroyStrawBedOnUse\":false,"
                + "\"cooldownTicks\":-5,\"timeChangeLimit\":0,\"weatherChangeLimit\":4,\"antiSpamWindowTicks\":12000}";
            Files.writeString(path, valid);
            SleepMenuMod.SleepMenuConfig loaded = SleepMenuMod.SleepMenuConfig.load(path);
            require(loaded.noLuckPermsAccessMode == SleepMenuMod.NoLuckPermsAccessMode.OP_ONLY,
                "Operator access must be preserved");
            require(loaded.allowStrawBed, "Straw bed setting should load");
            require(loaded.cooldownTicks == 0, "Negative cooldown should normalize");
            require(loaded.timeChangeLimit == 0, "Disabled limit should remain disabled");
            require(valid.equals(Files.readString(path)), "Loading must preserve the original file");

            for (String invalid : new String[] {"{broken", "null", "", "[]", "{} /* unfinished", "{\"cooldownTicks\":\"invalid\"}"}) {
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

    @Test
    void migratesMissingOptionsWithoutChangingExistingContent() throws Exception {
        Path directory = Files.createTempDirectory("sleepmenu-migration-test-");
        Path path = directory.resolve("sleepmenu.json");
        try {
            String legacy = "// A brace in a comment: {\r\n/* another { */ {\r\n"
                + "  // Existing settings\r\n"
                + "  \"cooldownTicks\": 123,\r\n"
                + "  \"timeChangeLimit\": 0,\r\n"
                + "  \"allowStrawBed\": true,\r\n"
                + "  \"noLuckPermsAccess\": \"OP_ONLY\",\r\n"
                + "  \"customKey\": \"https://example.test/{/*text*/}\"\r\n} // trailing }";
            Files.writeString(path, legacy);
            SleepMenuMod.SleepMenuConfig loaded = SleepMenuMod.SleepMenuConfig.load(path);
            require(loaded.cooldownTicks == 123, "Migration must preserve custom cooldowns");
            require(loaded.timeChangeLimit == 0, "Migration must preserve disabled limits");
            require(loaded.allowStrawBed, "Migration must preserve existing straw bed settings");
            require(!loaded.destroyStrawBedOnUse, "Missing options should use defaults");
            require(loaded.noLuckPermsAccessMode == SleepMenuMod.NoLuckPermsAccessMode.OP_ONLY,
                "Migration must preserve restricted access");

            String migrated = Files.readString(path);
            require(migrated.contains("\"destroyStrawBedOnUse\": false"), "Missing options must be written");
            require(migrated.contains("\"antiSpamWindowTicks\": 12000"), "All missing options must be added");
            require(migrated.contains("\"weatherChangeLimit\": 4"), "Missing action limits must be added");
            int insertion = legacy.indexOf("*/ {") + 4;
            require(migrated.startsWith(legacy.substring(0, insertion)), "Leading comments must be preserved");
            require(migrated.endsWith(legacy.substring(insertion)), "Existing fields and comments must remain intact");
            SleepMenuMod.SleepMenuConfig.load(path);
            require(migrated.equals(Files.readString(path)), "Repeated loads must not rewrite migrated configs");

            Files.writeString(path, "{/* empty config */}");
            SleepMenuMod.SleepMenuConfig.load(path);
            String emptyMigrated = Files.readString(path);
            require(emptyMigrated.contains("/* empty config */"), "Empty object comments must survive");
            SleepMenuMod.SleepMenuConfig.load(path);
            require(emptyMigrated.equals(Files.readString(path)), "Empty object migration must produce valid JSON");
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
