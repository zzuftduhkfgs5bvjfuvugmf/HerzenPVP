package de.herzenpvp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static net.minecraft.server.command.CommandManager.*;

public final class HerzenPvP implements ModInitializer {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Map<UUID, Integer> HEARTS = new HashMap<>();
    // Wall-clock deadlines survive a normal server restart.
    private static final Map<UUID, Long> COMBAT_UNTIL = new HashMap<>();
    private static final Map<UUID, List<ItemStack>> PENDING_INVENTORIES = new HashMap<>();
    private static Config config = new Config();
    private static MinecraftServer SERVER;
    private static Path configPath;
    private static Path playerDataPath;

    public static final class Config {
        public int startingHearts = 3;
        public int combatSeconds = 7;
        public int maxCombatSeconds = 300;
        public double lostItemPercentage = 0.50;
        public String zeroHeartBehavior = "SPECTATOR";
    }
    private static final class SavedData {
        Map<String,Integer> hearts = new HashMap<>();
        Map<String,Long> combatUntil = new HashMap<>();
    }

    @Override public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> { SERVER = server; load(server.getRunDirectory().resolve("config")); });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> { save(); SERVER = null; });

        AttackEntityCallback.EVENT.register((player, world, hand, entity, hitResult) -> {
            if (!world.isClient() && player instanceof ServerPlayerEntity attacker
                    && entity instanceof ServerPlayerEntity target && attacker != target) {
                tag(attacker);
                tag(target);
            }
            return ActionResult.PASS;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            long now = System.currentTimeMillis();
            for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
                Long until = COMBAT_UNTIL.get(player.getUuid());
                String status = "§c♥ " + hearts(player);
                if (until != null && until <= now) {
                    COMBAT_UNTIL.remove(player.getUuid());
                    player.sendMessage(Text.literal("§aKampf beendet"), true);
                    until = null;
                }
                if (until != null) {
                    long seconds = (until - now + 999) / 1000;
                    status += "  §c⚔ " + (seconds / 60) + ":" + String.format(Locale.ROOT, "%02d", seconds % 60);
                }
                player.sendMessage(Text.literal(status), true);
            }
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayerEntity player = handler.player;
            if (hearts(player) <= 0) applyZeroHeartBehavior(player);
        });

        ServerLivingEntityEvents.ALLOW_DEATH.register((LivingEntity entity, DamageSource source, float amount) -> {
            if (!(entity instanceof ServerPlayerEntity victim) || !inCombat(victim)) return true;
            if (!(source.getAttacker() instanceof ServerPlayerEntity)) return true;
            // A totem prevents ALLOW_DEATH from being reached; ordinary environmental deaths never cost hearts.
            HEARTS.put(victim.getUuid(), Math.max(0, hearts(victim) - 1));
            List<ItemStack> contents = copyInventory(victim);
            removeRandomItems(contents, config.lostItemPercentage, victim.getRandom());
            PENDING_INVENTORIES.put(victim.getUuid(), contents);
            victim.getInventory().clear();
            COMBAT_UNTIL.remove(victim.getUuid());
            save();
            victim.sendMessage(Text.literal("§cDu hast ein Herz verloren! §fNoch: " + hearts(victim)), false);
            return true;
        });

        ServerPlayerEvents.COPY_FROM.register((oldPlayer, newPlayer, alive) -> {
            List<ItemStack> saved = PENDING_INVENTORIES.remove(oldPlayer.getUuid());
            if (saved != null) {
                for (int i = 0; i < Math.min(saved.size(), newPlayer.getInventory().size()); i++)
                    newPlayer.getInventory().setStack(i, saved.get(i).copy());
                newPlayer.getInventory().markDirty();
            }
            if (!alive && hearts(newPlayer) <= 0) applyZeroHeartBehavior(newPlayer);
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayerEntity player = handler.player;
            if (inCombat(player)) {
                HEARTS.put(player.getUuid(), Math.max(0, hearts(player) - 1));
                removeRandomItemsFromInventory(player, config.lostItemPercentage);
                COMBAT_UNTIL.remove(player.getUuid());
                save();
                player.sendMessage(Text.literal("§cLogout im Kampf: ein Herz verloren!"), false);
                if (hearts(player) <= 0) applyZeroHeartBehavior(player);
            }
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(literal("herzen").requires(source -> source.getPermissions().hasPermission(new net.minecraft.command.permission.Permission.Level(net.minecraft.command.permission.PermissionLevel.GAMEMASTERS)))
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
                        HEARTS.put(target.getUuid(), count); save();
                        ctx.getSource().sendFeedback(() -> Text.literal("Herzen gesetzt: " + count), true);
                        return count;
                    }))))
                .then(literal("add").then(argument("spieler", net.minecraft.command.argument.EntityArgumentType.player())
                    .then(argument("anzahl", com.mojang.brigadier.arguments.IntegerArgumentType.integer())
                    .executes(ctx -> {
                        ServerPlayerEntity target = net.minecraft.command.argument.EntityArgumentType.getPlayer(ctx, "spieler");
                        int count = Math.max(0, hearts(target) + com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "anzahl"));
                        HEARTS.put(target.getUuid(), count); save();
                        ctx.getSource().sendFeedback(() -> Text.literal("Neue Herzen: " + count), true);
                        return count;
                    }))))
                .then(literal("reset").then(argument("spieler", net.minecraft.command.argument.EntityArgumentType.player())
                    .executes(ctx -> {
                        ServerPlayerEntity target = net.minecraft.command.argument.EntityArgumentType.getPlayer(ctx, "spieler");
                        HEARTS.put(target.getUuid(), config.startingHearts); save();
                        ctx.getSource().sendFeedback(() -> Text.literal("Herzen zurückgesetzt."), true);
                        return config.startingHearts;
                    }))))
        );
    }

    private static int hearts(ServerPlayerEntity player) {
        return HEARTS.computeIfAbsent(player.getUuid(), id -> config.startingHearts);
    }
    private static boolean inCombat(ServerPlayerEntity player) {
        return COMBAT_UNTIL.getOrDefault(player.getUuid(), 0L) > System.currentTimeMillis();
    }
    private static void tag(ServerPlayerEntity player) {
        long now = System.currentTimeMillis();
        long add = Math.max(1, config.combatSeconds) * 1000L;
        long max = Math.max(1, config.maxCombatSeconds) * 1000L;
        long current = Math.max(now, COMBAT_UNTIL.getOrDefault(player.getUuid(), now));
        COMBAT_UNTIL.put(player.getUuid(), Math.min(now + max, current + add));
        save();
    }
    private static List<ItemStack> copyInventory(ServerPlayerEntity player) {
        List<ItemStack> copy = new ArrayList<>();
        for (int i = 0; i < player.getInventory().size(); i++) copy.add(player.getInventory().getStack(i).copy());
        return copy;
    }
    private static void removeRandomItemsFromInventory(ServerPlayerEntity player, double percentage) {
        List<ItemStack> stacks = copyInventory(player);
        removeRandomItems(stacks, percentage, player.getRandom());
        for (int i = 0; i < Math.min(stacks.size(), player.getInventory().size()); i++)
            player.getInventory().setStack(i, stacks.get(i));
        player.getInventory().markDirty();
    }
    private static void removeRandomItems(List<ItemStack> stacks, double percentage, net.minecraft.util.math.random.Random random) {
        int total = stacks.stream().mapToInt(ItemStack::getCount).sum();
        int remove = (int)Math.ceil(total * Math.max(0.0, Math.min(1.0, percentage)));
        for (int n = 0; n < remove && total > 0; n++) {
            int pick = random.nextInt(total);
            for (ItemStack stack : stacks) {
                if (pick < stack.getCount()) { stack.decrement(1); total--; break; }
                pick -= stack.getCount();
            }
        }
    }
    private static void applyZeroHeartBehavior(ServerPlayerEntity player) {
        switch (config.zeroHeartBehavior.toUpperCase(Locale.ROOT)) {
            case "BAN" -> {
                if (SERVER != null) SERVER.getPlayerManager().getUserBanList().add(
                    new net.minecraft.server.BannedPlayerEntry(new net.minecraft.server.PlayerConfigEntry(player.getGameProfile())));
                player.networkHandler.disconnect(Text.literal("Du hast keine Herzen mehr."));
            }
            case "REVIVE" -> {
                HEARTS.put(player.getUuid(), Math.max(1, config.startingHearts));
                player.sendMessage(Text.literal("§aDu wurdest wiederbelebt."), false);
            }
            default -> {
                player.changeGameMode(net.minecraft.world.GameMode.SPECTATOR);
                player.sendMessage(Text.literal("§cKeine Herzen mehr – Zuschauermodus."), false);
            }
        }
        save();
    }
    private static void load(Path directory) {
        try {
            Files.createDirectories(directory);
            configPath = directory.resolve("herzenpvp.json");
            playerDataPath = directory.resolve("herzenpvp_players.json");
            if (Files.exists(configPath)) {
                Config loaded = GSON.fromJson(Files.readString(configPath), Config.class);
                if (loaded != null) config = loaded;
            } else Files.writeString(configPath, GSON.toJson(config));
            if (Files.exists(playerDataPath)) {
                SavedData saved = GSON.fromJson(Files.readString(playerDataPath), SavedData.class);
                if (saved != null) {
                    if (saved.hearts != null) saved.hearts.forEach((id, value) -> HEARTS.put(UUID.fromString(id), value));
                    if (saved.combatUntil != null) saved.combatUntil.forEach((id, value) -> {
                        if (value > System.currentTimeMillis()) COMBAT_UNTIL.put(UUID.fromString(id), value);
                    });
                }
            }
        } catch (Exception e) {
            System.err.println("[HerzenPvP] Config konnte nicht geladen werden: " + e);
        }
    }
    private static void save() {
        if (playerDataPath == null) return;
        try {
            SavedData data = new SavedData();
            HEARTS.forEach((id, count) -> data.hearts.put(id.toString(), count));
            COMBAT_UNTIL.forEach((id, until) -> { if (until > System.currentTimeMillis()) data.combatUntil.put(id.toString(), until); });
            Files.writeString(playerDataPath, GSON.toJson(data));
        } catch (IOException e) {
            System.err.println("[HerzenPvP] Speichern fehlgeschlagen: " + e.getMessage());
        }
    }
}
