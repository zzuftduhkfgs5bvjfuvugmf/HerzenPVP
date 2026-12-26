package de.herzenpvp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static net.minecraft.server.command.CommandManager.*;

public final class HerzenPvP implements ModInitializer {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Map<UUID, Integer> HEARTS = new HashMap<>();
    private static final Map<UUID, Long> COMBAT_UNTIL = new HashMap<>();
    private static Config config = new Config();
    private static Path configPath;
    private static Path playerDataPath;

    public static final class Config {
        public int startingHearts = 3;
        public int combatSeconds = 7;
        public int maxCombatSeconds = 300;
        public double lostItemPercentage = 0.5;
        public String zeroHeartBehavior = "SPECTATOR";
    }

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            Path dir = server.getRunDirectory().resolve("config");
            try {
                Files.createDirectories(dir);
                configPath = dir.resolve("herzenpvp.json");
                playerDataPath = dir.resolve("herzenpvp_players.json");
                if (Files.exists(configPath)) config = GSON.fromJson(Files.readString(configPath), Config.class);
                else Files.writeString(configPath, GSON.toJson(config));
                if (Files.exists(playerDataPath)) {
                    Map<String, Double> saved = GSON.fromJson(Files.readString(playerDataPath), Map.class);
                    if (saved != null) saved.forEach((k, v) -> HEARTS.put(UUID.fromString(k), v.intValue()));
                }
            } catch (IOException e) {
                throw new RuntimeException("Could not load HerzenPvP config", e);
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> savePlayers());

        AttackEntityCallback.EVENT.register((player, world, hand, entity, hitResult) -> {
            if (!world.isClient() && player instanceof ServerPlayerEntity attacker
                    && entity instanceof ServerPlayerEntity target && attacker != target) {
                tag(attacker);
                tag(target);
            }
            return ActionResult.PASS;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            long now = server.getOverworld().getTime();
            for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
                Long until = COMBAT_UNTIL.get(player.getUuid());
                if (until == null) continue;
                if (until <= now) {
                    COMBAT_UNTIL.remove(player.getUuid());
                    player.sendMessage(Text.literal("§aKampf beendet"), true);
                } else {
                    long seconds = (until - now + 19) / 20;
                    player.sendMessage(Text.literal("§c⚔ Kampf: §f" + (seconds / 60) + ":" + String.format(Locale.ROOT, "%02d", seconds % 60)), true);
                }
            }
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(literal("herzen").requires(source -> source.hasPermissionLevel(2))
                .then(literal("get").then(argument("spieler", net.minecraft.command.argument.EntityArgumentType.player())
                    .executes(ctx -> {
                        ServerPlayerEntity target = net.minecraft.command.argument.EntityArgumentType.getPlayer(ctx, "spieler");
                        int count = hearts(target);
                        ctx.getSource().sendFeedback(() -> Text.literal(target.getName().getString() + ": " + count + " Herzen"), false);
                        return count;
                    })))
                .then(literal("set").then(argument("spieler", net.minecraft.command.argument.EntityArgumentType.player())
                    .then(argument("anzahl", com.mojang.brigadier.arguments.IntegerArgumentType.integer(0))
                    .executes(ctx -> {
                        ServerPlayerEntity target = net.minecraft.command.argument.EntityArgumentType.getPlayer(ctx, "spieler");
                        int count = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "anzahl");
                        HEARTS.put(target.getUuid(), count); savePlayers();
                        ctx.getSource().sendFeedback(() -> Text.literal("Herzen gesetzt: " + count), true);
                        return count;
                    }))))
                .then(literal("add").then(argument("spieler", net.minecraft.command.argument.EntityArgumentType.player())
                    .then(argument("anzahl", com.mojang.brigadier.arguments.IntegerArgumentType.integer())
                    .executes(ctx -> {
                        ServerPlayerEntity target = net.minecraft.command.argument.EntityArgumentType.getPlayer(ctx, "spieler");
                        int count = Math.max(0, hearts(target) + com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "anzahl"));
                        HEARTS.put(target.getUuid(), count); savePlayers();
                        ctx.getSource().sendFeedback(() -> Text.literal("Neue Herzen: " + count), true);
                        return count;
                    }))))
                .then(literal("reset").then(argument("spieler", net.minecraft.command.argument.EntityArgumentType.player())
                    .executes(ctx -> {
                        ServerPlayerEntity target = net.minecraft.command.argument.EntityArgumentType.getPlayer(ctx, "spieler");
                        HEARTS.put(target.getUuid(), config.startingHearts); savePlayers();
                        ctx.getSource().sendFeedback(() -> Text.literal("Herzen zurückgesetzt."), true);
                        return config.startingHearts;
                    }))))
        );
    }

    private static int hearts(ServerPlayerEntity player) {
        return HEARTS.computeIfAbsent(player.getUuid(), id -> config.startingHearts);
    }

    private static void tag(ServerPlayerEntity player) {
        long now = player.getServerWorld().getTime();
        long duration = Math.max(1, config.combatSeconds) * 20L;
        long maximum = Math.max(1, config.maxCombatSeconds) * 20L;
        long current = Math.max(now, COMBAT_UNTIL.getOrDefault(player.getUuid(), now));
        COMBAT_UNTIL.put(player.getUuid(), Math.min(now + maximum, current + duration));
    }

    private static void savePlayers() {
        if (playerDataPath == null) return;
        Map<String, Integer> saved = new HashMap<>();
        HEARTS.forEach((id, count) -> saved.put(id.toString(), count));
        try { Files.writeString(playerDataPath, GSON.toJson(saved)); }
        catch (IOException e) { System.err.println("[HerzenPvP] Could not save players: " + e.getMessage()); }
    }
}
