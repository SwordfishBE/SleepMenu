package net.sleepmenu;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.permission.v1.PermissionContextOwner;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.Version;
import net.minecraft.ChatFormatting;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

public class SleepMenuMod implements ModInitializer {
    public static final String MOD_ID = "sleepmenu";
    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    private static final String MODRINTH_PROJECT_ID = "aZy0VkOR";
    private static final ModMetadata MOD_METADATA = FabricLoader.getInstance()
        .getModContainer(MOD_ID)
        .orElseThrow(() -> new IllegalStateException("Missing mod metadata for " + MOD_ID))
        .getMetadata();
    private static final String MOD_NAME = MOD_METADATA.getName();
    private static final String LOG_PREFIX = "[" + MOD_NAME + "]";
    private static SleepMenuMod INSTANCE;

    // LuckPerms maps Fabric's namespace:path to the existing namespace.path node.
    private static final Identifier PERM_USE = Identifier.fromNamespaceAndPath(MOD_ID, "use");
    private static final Identifier PERM_TIME_DAY = Identifier.fromNamespaceAndPath(MOD_ID, "time.day");
    private static final Identifier PERM_TIME_MIDNIGHT = Identifier.fromNamespaceAndPath(MOD_ID, "time.midnight");
    private static final Identifier PERM_TIME_NIGHT = Identifier.fromNamespaceAndPath(MOD_ID, "time.night");
    private static final Identifier PERM_TIME_NOON = Identifier.fromNamespaceAndPath(MOD_ID, "time.noon");
    private static final Identifier PERM_WEATHER_CLEAR = Identifier.fromNamespaceAndPath(MOD_ID, "weather.clear");
    private static final Identifier PERM_WEATHER_RAIN = Identifier.fromNamespaceAndPath(MOD_ID, "weather.rain");
    private static final Identifier PERM_WEATHER_THUNDER = Identifier.fromNamespaceAndPath(MOD_ID, "weather.thunder");

    private static final List<MenuAction> MENU_ACTIONS = List.of(
        MenuAction.time("day", "Day", 1000L, PERM_TIME_DAY, "Made it day"),
        MenuAction.time("midnight", "Midnight", 18000L, PERM_TIME_MIDNIGHT, "Made it midnight"),
        MenuAction.time("night", "Night", 13000L, PERM_TIME_NIGHT, "Made it night"),
        MenuAction.time("noon", "Noon", 6000L, PERM_TIME_NOON, "Made it noon"),
        MenuAction.weather("clear", "Clear", false, false, PERM_WEATHER_CLEAR, "Set weather to clear"),
        MenuAction.weather("rain", "Rain", true, false, PERM_WEATHER_RAIN, "Set weather to rain"),
        MenuAction.weather("thunder", "Thunder", true, true, PERM_WEATHER_THUNDER, "Set weather to thunder")
    );

    private static final Map<String, MenuAction> ACTIONS_BY_ID = buildActionIndex();

    private final Map<UUID, PlayerMenuState> states = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastActionTickByPlayer = new ConcurrentHashMap<>();
    private final Map<ActionType, ArrayDeque<Long>> recentActionTicksByType = new EnumMap<>(ActionType.class);

    private volatile SleepMenuConfig config;
    private PermissionService permissionService;
    private long serverTick;

    @Override
    public void onInitialize() {
        INSTANCE = this;
        config = SleepMenuConfig.load();
        permissionService = new PermissionService(config);
        initializeRateLimitState();

        registerCommands();
        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            resetSessionState();
            applyConfig(SleepMenuConfig.load());
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> resetSessionState());
        ServerTickEvents.END_SERVER_TICK.register(this::onServerTick);
        UpdateChecker.checkForUpdatesAsync();

        LOGGER.info("{} Mod initialized. Version: {}", LOG_PREFIX, currentModVersion());
    }

    private void registerCommands() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> dispatcher.register(
            Commands.literal("sleepmenu")
                .then(Commands.literal("reload").executes(context -> {
                    CommandSourceStack source = context.getSource();
                    if (!isAdminSource(source)) {
                        source.sendFailure(Component.literal("You do not have permission to reload Sleep Menu."));
                        return 0;
                    }

                    if (!reloadConfig(true)) {
                        source.sendFailure(Component.literal("[SleepMenu] Config reload failed. Previous settings remain active; check the server log."));
                        return 0;
                    }
                    source.sendSuccess(() -> Component.literal("[SleepMenu] Config reloaded."), false);
                    return 1;
                }))
                .then(Commands.literal("open").executes(context -> {
                    ServerPlayer player = context.getSource().getPlayerOrException();
                    return openMenuForPlayer(player, true) ? 1 : 0;
                }))
                .then(Commands.literal("set")
                    .then(Commands.argument("option", StringArgument.word())
                        .suggests(SuggestionProviders.serverOnly((server, context, builder) -> {
                            for (MenuAction action : MENU_ACTIONS) {
                                builder.suggest(action.id);
                            }
                            return builder.buildFuture();
                        }))
                        .executes(context -> executeSetCommand(context.getSource(), StringArgument.getString(context, "option")))))
        ));
    }

    private int executeSetCommand(CommandSourceStack source, String rawOption) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();

        MenuAction action = ACTIONS_BY_ID.get(rawOption.toLowerCase(Locale.ROOT));
        if (action == null) {
            source.sendFailure(Component.literal("Unknown sleep menu option."));
            return 0;
        }

        return executeAction(source, player, action, true) ? 1 : 0;
    }

    private boolean isAdminSource(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            return true;
        }

        return player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
    }

    private boolean reloadConfig(boolean viaCommand) {
        SleepMenuConfig loaded;
        try {
            loaded = SleepMenuConfig.load();
        } catch (IllegalStateException e) {
            LOGGER.error("{} Config reload failed; keeping previous settings.", LOG_PREFIX, e);
            return false;
        }
        applyConfig(loaded);
        if (viaCommand) {
            LOGGER.info("{} Config reloaded via command.", LOG_PREFIX);
        }
        return true;
    }

    private void applyConfig(SleepMenuConfig updatedConfig) {
        this.config = updatedConfig;
        this.permissionService = new PermissionService(this.config);
        initializeRateLimitState();
    }

    private void resetSessionState() {
        states.clear();
        lastActionTickByPlayer.clear();
        initializeRateLimitState();
        serverTick = 0;
    }

    private void initializeRateLimitState() {
        recentActionTicksByType.clear();
        for (ActionType type : ActionType.values()) {
            recentActionTicksByType.put(type, new ArrayDeque<>());
        }
    }

    private void onServerTick(MinecraftServer server) {
        serverTick++;
        Set<UUID> online = new HashSet<>();

        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID uuid = player.getUUID();
            online.add(uuid);

            PlayerMenuState state = states.computeIfAbsent(uuid, ignored -> new PlayerMenuState());
            boolean onBed = getSupportedBed(player) != null;

            if (onBed && !state.onBed) {
                state.onBed = true;
                state.hintTicker = 0;
                openMenuForPlayer(player, false);
            } else if (!onBed && state.onBed) {
                state.onBed = false;
                state.hintTicker = 0;
                player.sendOverlayMessage(Component.empty());
            }

            if (!onBed) {
                continue;
            }

            if (!permissionService.hasPermission(player, PERM_USE)) {
                if (state.hintTicker % 40 == 0) {
                    player.sendOverlayMessage(Component.literal("You do not have permission to use Sleep Menu."));
                }
                state.hintTicker++;
                continue;
            }

            if (state.hintTicker % 40 == 0) {
                player.sendOverlayMessage(Component.literal("Sleep Menu: click chat buttons, or use /sleepmenu open"));
            }
            state.hintTicker++;
        }

        states.keySet().retainAll(online);
        lastActionTickByPlayer.values().removeIf(tick -> serverTick - tick >= config.cooldownTicks);
        for (ArrayDeque<Long> ticks : recentActionTicksByType.values()) {
            pruneExpiredActionTicks(ticks, serverTick);
        }
    }

    private boolean openMenuForPlayer(ServerPlayer player, boolean fromCommand) {
        if (!isStandingOnBed(player)) {
            if (fromCommand) {
                player.sendSystemMessage(Component.literal("Stand on " + getBedUseLabel() + " to use Sleep Menu."));
            }
            return false;
        }

        if (!permissionService.hasPermission(player, PERM_USE)) {
            player.sendSystemMessage(Component.literal("You do not have permission to use Sleep Menu."));
            return false;
        }

        player.sendSystemMessage(Component.literal("[SleepMenu] Choose an option:").withStyle(ChatFormatting.LIGHT_PURPLE));
        player.sendSystemMessage(buildClickableRow("Time", List.of("day", "midnight", "night", "noon")));
        player.sendSystemMessage(buildClickableRow("Weather", List.of("clear", "rain", "thunder")));
        return true;
    }

    private MutableComponent buildClickableRow(String title, List<String> ids) {
        MutableComponent row = Component.literal(title + ": ").withStyle(ChatFormatting.GOLD);

        for (int i = 0; i < ids.size(); i++) {
            MenuAction action = ACTIONS_BY_ID.get(ids.get(i));
            if (action == null) {
                continue;
            }

            row.append(Component.literal("[" + action.label + "]")
                .withStyle(style -> style
                    .withColor(ChatFormatting.AQUA)
                    .withClickEvent(new ClickEvent.RunCommand("/sleepmenu set " + action.id))
                    .withHoverEvent(new HoverEvent.ShowText(Component.literal("Click to apply: " + action.label)))));

            if (i < ids.size() - 1) {
                row.append(Component.literal(" ").withStyle(ChatFormatting.GRAY));
            }
        }

        return row;
    }

    private boolean executeAction(CommandSourceStack source, ServerPlayer player, MenuAction action, boolean fromDirectSet) {
        MinecraftServer server = source.getServer();
        SupportedBed supportedBed = getSupportedBed(player);
        if (supportedBed == null) {
            player.sendOverlayMessage(Component.literal("Stand on " + getBedUseLabel() + " to use Sleep Menu."));
            return false;
        }

        if (!permissionService.hasPermission(player, PERM_USE)) {
            player.sendOverlayMessage(Component.literal("You do not have permission to use Sleep Menu."));
            return false;
        }

        if (!permissionService.hasPermission(player, action.permissionNode)) {
            player.sendOverlayMessage(Component.literal("You do not have permission for this option."));
            return false;
        }

        long nowTick = serverTick;
        long lastTick = lastActionTickByPlayer.getOrDefault(player.getUUID(), Long.MIN_VALUE / 2);
        long elapsed = nowTick - lastTick;
        if (elapsed < config.cooldownTicks) {
            long remaining = config.cooldownTicks - elapsed;
            player.sendOverlayMessage(Component.literal("Sleep Menu cooldown: " + remaining + " ticks left."));
            return false;
        }

        String antiSpamMessage = getAntiSpamBlockMessage(action.type, nowTick);
        if (antiSpamMessage != null) {
            player.sendOverlayMessage(Component.literal(antiSpamMessage));
            return false;
        }

        boolean applied = switch (action.type) {
            case TIME -> setTime(server, action.targetTime);
            case WEATHER -> setWeather(server, action.raining, action.thundering);
        };

        if (!applied) {
            player.sendOverlayMessage(Component.literal("Could not apply Sleep Menu action right now."));
            return false;
        }

        if (config.cooldownTicks > 0) {
            lastActionTickByPlayer.put(player.getUUID(), nowTick);
        }
        recordSuccessfulAction(action.type, nowTick);
        broadcastAction(server, player, action.broadcastMessage);
        destroyStrawBedAfterUse(player, supportedBed);

        if (fromDirectSet) {
            player.sendOverlayMessage(Component.literal("Applied: " + action.label));
        }

        return true;
    }

    private boolean setTime(MinecraftServer server, long targetTime) {
        server.getCommands().performPrefixedCommand(
            server.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS).withSuppressedOutput(),
            "time set " + targetTime
        );
        return true;
    }

    private boolean setWeather(MinecraftServer server, boolean raining, boolean thundering) {
        String weatherCommand;
        if (!raining && !thundering) {
            weatherCommand = "weather clear";
        } else if (thundering) {
            weatherCommand = "weather thunder";
        } else {
            weatherCommand = "weather rain";
        }

        server.getCommands().performPrefixedCommand(
            server.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS).withSuppressedOutput(),
            weatherCommand
        );
        return true;
    }

    private String getAntiSpamBlockMessage(ActionType actionType, long nowTick) {
        int changeLimit = getActionLimit(actionType);
        if (changeLimit <= 0 || config.antiSpamWindowTicks <= 0) {
            return null;
        }

        ArrayDeque<Long> actionTicks = recentActionTicksByType.computeIfAbsent(actionType, ignored -> new ArrayDeque<>());
        pruneExpiredActionTicks(actionTicks, nowTick);
        if (actionTicks.size() < changeLimit) {
            return null;
        }

        long oldestRelevantTick = actionTicks.peekFirst();
        long remainingTicks = Math.max(1L, config.antiSpamWindowTicks - (nowTick - oldestRelevantTick));
        return getActionLabel(actionType) + " anti-spam is active: limit reached for the last "
            + config.antiSpamWindowTicks + " ticks. Try again in about " + remainingTicks + " ticks.";
    }

    private void recordSuccessfulAction(ActionType actionType, long nowTick) {
        if (config.antiSpamWindowTicks <= 0 || getActionLimit(actionType) <= 0) {
            return;
        }

        ArrayDeque<Long> actionTicks = recentActionTicksByType.computeIfAbsent(actionType, ignored -> new ArrayDeque<>());
        pruneExpiredActionTicks(actionTicks, nowTick);
        actionTicks.addLast(nowTick);
    }

    private void pruneExpiredActionTicks(ArrayDeque<Long> actionTicks, long nowTick) {
        while (!actionTicks.isEmpty() && nowTick - actionTicks.peekFirst() >= config.antiSpamWindowTicks) {
            actionTicks.removeFirst();
        }
    }

    private int getActionLimit(ActionType actionType) {
        return switch (actionType) {
            case TIME -> config.timeChangeLimit;
            case WEATHER -> config.weatherChangeLimit;
        };
    }

    private String getActionLabel(ActionType actionType) {
        return switch (actionType) {
            case TIME -> "Time";
            case WEATHER -> "Weather";
        };
    }

    private void broadcastAction(MinecraftServer server, ServerPlayer actor, String action) {
        Component message = Component.literal(actor.getName().getString() + ": " + action);
        server.getPlayerList().broadcastSystemMessage(message, false);
    }

    private boolean isStandingOnBed(ServerPlayer player) {
        return getSupportedBed(player) != null;
    }

    private SupportedBed getSupportedBed(ServerPlayer player) {
        SupportedBed feet = getSupportedBedAt(player, player.blockPosition());
        if (feet != null) {
            return feet;
        }

        return getSupportedBedAt(player, player.blockPosition().below());
    }

    private SupportedBed getSupportedBedAt(ServerPlayer player, BlockPos pos) {
        BlockState state = player.level().getBlockState(pos);
        if (state.is(BlockTags.BEDS)) {
            return new SupportedBed(pos, false);
        }

        if (config.allowStrawBed && state.is(Blocks.STRAW_BED)) {
            return new SupportedBed(pos, true);
        }

        return null;
    }

    private void destroyStrawBedAfterUse(ServerPlayer player, SupportedBed supportedBed) {
        if (!supportedBed.strawBed() || !config.destroyStrawBedOnUse) {
            return;
        }

        BlockState state = player.level().getBlockState(supportedBed.pos());
        if (!state.is(Blocks.STRAW_BED)) {
            return;
        }

        player.level().playSound(null, supportedBed.pos(), SoundEvents.STRAW_BED_BREAK_LEAVE, SoundSource.BLOCKS, 1.0F, 1.0F);
        player.level().setBlockAndUpdate(supportedBed.pos(), Blocks.AIR.defaultBlockState());
    }

    private String getBedUseLabel() {
        return config.allowStrawBed ? "a bed or straw bed" : "a bed";
    }

    private static Map<String, MenuAction> buildActionIndex() {
        Map<String, MenuAction> map = new HashMap<>();
        for (MenuAction action : MENU_ACTIONS) {
            map.put(action.id, action);
        }
        return map;
    }

    private static void logDebug(String message, Object... arguments) {
        LOGGER.debug("{} " + message, prependLogPrefix(arguments));
    }

    private static Object[] prependLogPrefix(Object... arguments) {
        Object[] prefixed = new Object[arguments.length + 1];
        prefixed[0] = LOG_PREFIX;
        System.arraycopy(arguments, 0, prefixed, 1, arguments.length);
        return prefixed;
    }

    private static String currentModVersion() {
        return MOD_METADATA.getVersion().getFriendlyString();
    }

    static SleepMenuConfig loadConfigForEditing() {
        try {
            return SleepMenuConfig.load().copy();
        } catch (IllegalStateException e) {
            LOGGER.error("{} Could not load config for editing; showing current settings.", LOG_PREFIX, e);
            return INSTANCE.config.copy();
        }
    }

    static void applyEditedConfig(SleepMenuConfig editedConfig, MinecraftServer server) {
        SleepMenuConfig normalizedConfig = editedConfig.copy();
        normalizedConfig.normalize();
        Runnable apply = () -> {
            if (normalizedConfig.save() && INSTANCE != null) {
                INSTANCE.applyConfig(normalizedConfig);
            }
        };
        if (server != null) {
            server.execute(apply);
        } else {
            normalizedConfig.save();
        }
    }

    private static final class PlayerMenuState {
        private boolean onBed;
        private int hintTicker;
    }

    private record SupportedBed(BlockPos pos, boolean strawBed) {
    }

    private enum ActionType {
        TIME,
        WEATHER
    }

    private static final class MenuAction {
        private final String id;
        private final String label;
        private final ActionType type;
        private final long targetTime;
        private final boolean raining;
        private final boolean thundering;
        private final Identifier permissionNode;
        private final String broadcastMessage;

        private MenuAction(String id, String label, ActionType type, long targetTime, boolean raining, boolean thundering, Identifier permissionNode, String broadcastMessage) {
            this.id = id;
            this.label = label;
            this.type = type;
            this.targetTime = targetTime;
            this.raining = raining;
            this.thundering = thundering;
            this.permissionNode = permissionNode;
            this.broadcastMessage = broadcastMessage;
        }

        private static MenuAction time(String id, String label, long targetTime, Identifier permissionNode, String broadcastMessage) {
            return new MenuAction(id, label, ActionType.TIME, targetTime, false, false, permissionNode, broadcastMessage);
        }

        private static MenuAction weather(String id, String label, boolean raining, boolean thundering, Identifier permissionNode, String broadcastMessage) {
            return new MenuAction(id, label, ActionType.WEATHER, 0L, raining, thundering, permissionNode, broadcastMessage);
        }
    }

    private static final class PermissionService {
        private final SleepMenuConfig config;

        private PermissionService(SleepMenuConfig config) {
            this.config = config;
            if (FabricLoader.getInstance().isModLoaded("luckperms")) {
                logDebug("LuckPerms detected, permission nodes are active.");
            } else {
                logDebug("LuckPerms not found, fallback mode: {}", config.noLuckPermsAccessMode);
            }
        }

        private boolean hasPermission(ServerPlayer player, Identifier node) {
            boolean fallbackAllowed = switch (config.noLuckPermsAccessMode) {
                case EVERYONE -> true;
                case OP_ONLY -> player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
            };

            return ((PermissionContextOwner) player).checkPermission(node, fallbackAllowed);
        }
    }

    private static final class UpdateChecker {
        private static final Gson GSON = new Gson();
        private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
        private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

        private static void checkForUpdatesAsync() {
            CompletableFuture.runAsync(() -> {
                String currentVersion = currentModVersion();
                try {
                    HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create("https://api.modrinth.com/v2/project/" + MODRINTH_PROJECT_ID + "/version"))
                        .timeout(REQUEST_TIMEOUT)
                        .header("User-Agent", "SwordfishBE/SleepMenu/" + currentVersion)
                        .GET()
                        .build();

                    HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() != 200) {
                        LOGGER.debug("{} Modrinth update check failed with status {}.", LOG_PREFIX, response.statusCode());
                        return;
                    }

                    VersionCandidate newestVersion = findNewestPublishedVersion(response.body(), currentMinecraftVersion());
                    if (newestVersion == null) {
                        LOGGER.debug("{} Modrinth update check found no valid release entries.", LOG_PREFIX);
                        return;
                    }

                    if (isNewerVersion(newestVersion.versionNumber(), currentVersion)) {
                        LOGGER.info("{} New version available: {} (current: {})", LOG_PREFIX, newestVersion.versionNumber(), currentVersion);
                    } else {
                        LOGGER.debug("{} No update available. Current: {}, latest compatible: {}",
                            LOG_PREFIX,
                            currentVersion,
                            newestVersion.versionNumber());
                    }
                } catch (Exception e) {
                    if (e instanceof HttpConnectTimeoutException) {
                        LOGGER.debug("{} Modrinth update check timed out after {} seconds.", LOG_PREFIX, REQUEST_TIMEOUT.toSeconds());
                    } else {
                        LOGGER.debug("{} Modrinth update check failed.", LOG_PREFIX, e);
                    }
                }
            });
        }

        private static VersionCandidate findNewestPublishedVersion(String responseBody, String minecraftVersion) {
            JsonElement root = GSON.fromJson(responseBody, JsonElement.class);
            if (!(root instanceof JsonArray versions)) {
                return null;
            }

            VersionCandidate newestCompatibleRelease = null;
            VersionCandidate newestReleaseFallback = null;
            for (JsonElement element : versions) {
                if (!(element instanceof JsonObject versionObject)) {
                    continue;
                }

                String versionType = getString(versionObject, "version_type");
                if (!"release".equalsIgnoreCase(versionType)) {
                    continue;
                }

                String versionNumber = getString(versionObject, "version_number");
                if (!isValidVersionNumber(versionNumber)) {
                    continue;
                }

                Instant publishedAt = getPublishedAt(versionObject);
                if (publishedAt == null) {
                    continue;
                }

                VersionCandidate candidate = new VersionCandidate(versionNumber, publishedAt);
                if (isNewerCandidate(candidate, newestReleaseFallback)) {
                    newestReleaseFallback = candidate;
                }

                if (!jsonArrayContains(versionObject, "loaders", "fabric")) {
                    continue;
                }

                if (!jsonArrayContains(versionObject, "game_versions", minecraftVersion)) {
                    continue;
                }

                if (isNewerCandidate(candidate, newestCompatibleRelease)) {
                    newestCompatibleRelease = candidate;
                }
            }

            return newestCompatibleRelease != null ? newestCompatibleRelease : newestReleaseFallback;
        }

        private static String getString(JsonObject object, String key) {
            JsonElement element = object.get(key);
            if (element == null || element.isJsonNull()) {
                return null;
            }
            return element.getAsString();
        }

        private static boolean jsonArrayContains(JsonObject object, String key, String expectedValue) {
            JsonElement element = object.get(key);
            if (!(element instanceof JsonArray array) || expectedValue == null || expectedValue.isBlank()) {
                return false;
            }

            for (JsonElement arrayElement : array) {
                if (arrayElement != null
                    && arrayElement.isJsonPrimitive()
                    && expectedValue.equalsIgnoreCase(arrayElement.getAsString())) {
                    return true;
                }
            }

            return false;
        }

        private static Instant getPublishedAt(JsonObject versionObject) {
            String publishedAt = getString(versionObject, "date_published");
            if (publishedAt == null || publishedAt.isBlank()) {
                return null;
            }

            try {
                return Instant.parse(publishedAt);
            } catch (Exception e) {
                LOGGER.debug("{} Ignoring Modrinth version with invalid date_published: {}", LOG_PREFIX, publishedAt);
                return null;
            }
        }

        private static boolean isNewerCandidate(VersionCandidate candidate, VersionCandidate currentBest) {
            return currentBest == null || candidate.publishedAt().isAfter(currentBest.publishedAt());
        }

        private static boolean isNewerVersion(String candidateVersion, String currentVersion) {
            try {
                Version candidate = Version.parse(candidateVersion);
                Version current = Version.parse(currentVersion);
                return candidate.compareTo(current) > 0;
            } catch (Exception e) {
                LOGGER.debug("{} Failed to compare versions. Candidate: {}, current: {}",
                    LOG_PREFIX,
                    candidateVersion,
                    currentVersion,
                    e);
                return false;
            }
        }

        private static boolean isValidVersionNumber(String versionNumber) {
            if (versionNumber == null || versionNumber.isBlank()) {
                return false;
            }

            try {
                Version.parse(versionNumber);
                return true;
            } catch (Exception e) {
                LOGGER.debug("{} Ignoring Modrinth version with invalid version_number: {}", LOG_PREFIX, versionNumber);
                return false;
            }
        }

        private static String currentMinecraftVersion() {
            return SharedConstants.getCurrentVersion().id();
        }

        private record VersionCandidate(String versionNumber, Instant publishedAt) {
        }
    }

    enum NoLuckPermsAccessMode {
        EVERYONE,
        OP_ONLY
    }

    static final class SleepMenuConfig {
        private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
        private static Path configPath() {
            return FabricLoader.getInstance().getConfigDir().resolve("sleepmenu.json");
        }

        int cooldownTicks = 400;
        int antiSpamWindowTicks = 12000;
        int timeChangeLimit = 4;
        int weatherChangeLimit = 4;
        boolean allowStrawBed = false;
        boolean destroyStrawBedOnUse = false;
        String noLuckPermsAccess = "EVERYONE";
        transient NoLuckPermsAccessMode noLuckPermsAccessMode = NoLuckPermsAccessMode.EVERYONE;

        static SleepMenuConfig load() {
            return load(configPath());
        }

        static SleepMenuConfig load(Path path) {
            if (Files.notExists(path)) {
                SleepMenuConfig defaults = new SleepMenuConfig();
                defaults.save(path);
                return defaults;
            }

            try {
                String original = Files.readString(path);
                String json = stripJsonComments(original);
                JsonElement root = GSON.fromJson(json, JsonElement.class);
                if (!(root instanceof JsonObject properties)) {
                    throw new JsonSyntaxException("Expected a configuration object.");
                }
                SleepMenuConfig loaded = GSON.fromJson(properties, SleepMenuConfig.class);
                loaded.normalize();
                addMissingOptions(path, original, json, properties);
                return loaded;
            } catch (IOException | JsonSyntaxException e) {
                throw new IllegalStateException("Could not read config " + path + "; the file was not overwritten.", e);
            }
        }

        private static void addMissingOptions(Path path, String original, String json, JsonObject properties) throws IOException {
            JsonObject defaults = GSON.toJsonTree(new SleepMenuConfig()).getAsJsonObject();
            StringBuilder additions = new StringBuilder();
            for (Map.Entry<String, JsonElement> entry : defaults.entrySet()) {
                if (properties.has(entry.getKey())) {
                    continue;
                }
                if (!additions.isEmpty()) {
                    additions.append(',');
                }
                additions.append("\n  ").append(GSON.toJson(entry.getKey())).append(": ")
                    .append(GSON.toJson(entry.getValue()));
            }
            if (additions.isEmpty()) {
                return;
            }
            if (!properties.isEmpty()) {
                additions.append(',');
            }
            additions.append('\n');

            // Comment stripping preserves offsets so the original text can remain intact.
            int insertion = json.indexOf('{') + 1;
            String migrated = original.substring(0, insertion) + additions + original.substring(insertion);
            Path target = path.toAbsolutePath();
            Path temporary = Files.createTempFile(target.getParent(), "sleepmenu-", ".tmp");
            try {
                Files.writeString(temporary, migrated);
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        }

        SleepMenuConfig copy() {
            SleepMenuConfig copy = new SleepMenuConfig();
            copy.cooldownTicks = cooldownTicks;
            copy.antiSpamWindowTicks = antiSpamWindowTicks;
            copy.timeChangeLimit = timeChangeLimit;
            copy.weatherChangeLimit = weatherChangeLimit;
            copy.allowStrawBed = allowStrawBed;
            copy.destroyStrawBedOnUse = destroyStrawBedOnUse;
            copy.noLuckPermsAccess = noLuckPermsAccess;
            copy.noLuckPermsAccessMode = noLuckPermsAccessMode;
            return copy;
        }

        void normalize() {
            if (cooldownTicks < 0) {
                cooldownTicks = 0;
            }

            if (antiSpamWindowTicks < 0) {
                antiSpamWindowTicks = 0;
            }

            if (timeChangeLimit < 0) {
                timeChangeLimit = 0;
            }

            if (weatherChangeLimit < 0) {
                weatherChangeLimit = 0;
            }

            try {
                noLuckPermsAccessMode = NoLuckPermsAccessMode.valueOf(noLuckPermsAccess.toUpperCase(Locale.ROOT));
            } catch (Exception ignored) {
                noLuckPermsAccessMode = NoLuckPermsAccessMode.EVERYONE;
            }

            noLuckPermsAccess = noLuckPermsAccessMode.name();
        }

        boolean save() {
            return save(configPath());
        }

        private boolean save(Path path) {
            try {
                Files.createDirectories(path.toAbsolutePath().getParent());
                Files.writeString(path, toCommentedJson(this));
                return true;
            } catch (IOException e) {
                LOGGER.error("{} Failed to write config file: {}", LOG_PREFIX, path, e);
                return false;
            }
        }

        private static String toCommentedJson(SleepMenuConfig config) {
            StringBuilder sb = new StringBuilder();
            sb.append("{\n");
            appendComment(sb, "Minimum ticks between successful Sleep Menu actions for the same player.");
            appendComment(sb, "20 ticks = 1 second, so the default 400 ticks equals 20 seconds.");
            appendProperty(sb, "cooldownTicks", config.cooldownTicks, true);

            appendComment(sb, "Global anti-spam window for successful changes.");
            appendComment(sb, "Default 12000 ticks = 10 minutes. Set to 0 to disable the anti-spam window.");
            appendProperty(sb, "antiSpamWindowTicks", config.antiSpamWindowTicks, true);

            appendComment(sb, "Maximum successful time changes allowed for all players together within the anti-spam window.");
            appendComment(sb, "Set to 0 to disable the time anti-spam limit.");
            appendProperty(sb, "timeChangeLimit", config.timeChangeLimit, true);

            appendComment(sb, "Maximum successful weather changes allowed for all players together within the anti-spam window.");
            appendComment(sb, "Set to 0 to disable the weather anti-spam limit.");
            appendProperty(sb, "weatherChangeLimit", config.weatherChangeLimit, true);

            appendComment(sb, "Allow players to use Sleep Menu while standing on a straw bed.");
            appendProperty(sb, "allowStrawBed", config.allowStrawBed, true);

            appendComment(sb, "Destroy the straw bed after a successful Sleep Menu action.");
            appendComment(sb, "Only applies when allowStrawBed is true and the player is using a straw bed.");
            appendProperty(sb, "destroyStrawBedOnUse", config.destroyStrawBedOnUse, true);

            appendComment(sb, "Fallback access mode when LuckPerms is not installed on the server.");
            appendComment(sb, "Use EVERYONE to allow all players, or OP_ONLY to restrict access to operators.");
            appendProperty(sb, "noLuckPermsAccess", config.noLuckPermsAccess, false);
            sb.append("}\n");
            return sb.toString();
        }

        private static void appendComment(StringBuilder sb, String comment) {
            sb.append("  // ").append(comment).append('\n');
        }

        private static void appendProperty(StringBuilder sb, String key, int value, boolean trailingComma) {
            sb.append("  \"").append(key).append("\": ").append(value);
            if (trailingComma) {
                sb.append(',');
            }
            sb.append('\n').append('\n');
        }

        private static void appendProperty(StringBuilder sb, String key, boolean value, boolean trailingComma) {
            sb.append("  \"").append(key).append("\": ").append(value);
            if (trailingComma) {
                sb.append(',');
            }
            sb.append('\n').append('\n');
        }

        private static void appendProperty(StringBuilder sb, String key, String value, boolean trailingComma) {
            sb.append("  \"").append(key).append("\": ").append(GSON.toJson(value));
            if (trailingComma) {
                sb.append(',');
            }
            sb.append('\n').append('\n');
        }

        private static String stripJsonComments(String input) {
            StringBuilder sb = new StringBuilder(input.length());
            boolean inString = false;
            boolean escaping = false;
            boolean inLineComment = false;
            boolean inBlockComment = false;

            for (int i = 0; i < input.length(); i++) {
                char current = input.charAt(i);
                char next = i + 1 < input.length() ? input.charAt(i + 1) : '\0';

                if (inLineComment) {
                    if (current == '\n' || current == '\r') {
                        inLineComment = false;
                        sb.append(current);
                    } else {
                        sb.append(' ');
                    }
                    continue;
                }

                if (inBlockComment) {
                    if (current == '*' && next == '/') {
                        inBlockComment = false;
                        sb.append("  ");
                        i++;
                    } else {
                        sb.append(current == '\n' || current == '\r' ? current : ' ');
                    }
                    continue;
                }

                if (inString) {
                    sb.append(current);
                    if (escaping) {
                        escaping = false;
                    } else if (current == '\\') {
                        escaping = true;
                    } else if (current == '"') {
                        inString = false;
                    }
                    continue;
                }

                if (current == '"') {
                    inString = true;
                    sb.append(current);
                    continue;
                }

                if (current == '/' && next == '/') {
                    inLineComment = true;
                    sb.append("  ");
                    i++;
                    continue;
                }

                if (current == '/' && next == '*') {
                    inBlockComment = true;
                    sb.append("  ");
                    i++;
                    continue;
                }

                sb.append(current);
            }

            if (inBlockComment) {
                throw new JsonSyntaxException("Unterminated block comment.");
            }
            return sb.toString();
        }
    }
}
