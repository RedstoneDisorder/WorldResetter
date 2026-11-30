package redstonedisorder.worldresetter;

import net.fabricmc.api.ModInitializer;

import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.resources.Identifier;

import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.ServerStatsCounter;
import net.minecraft.stats.Stat;
import net.minecraft.world.clock.ServerClockManager;
import net.minecraft.world.clock.WorldClock;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.saveddata.WeatherData;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.WorldData;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class WorldResetter implements ModInitializer {
	public static final String MOD_ID = "worldresetter";

	// This logger is used to write text to the console and the log file.
	// It is considered best practice to use your mod id as the logger's name.
	// That way, it's clear which mod wrote info, warnings, and errors.
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	@Override
	public void onInitialize() {
		// This code runs as soon as Minecraft is in a mod-load-ready state.
		// However, some things (like resources) may still be uninitialized.
		// Proceed with mild caution.

		ResourceKey<Level> limboDimension = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath(MOD_ID, "limbo"));

		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> dispatcher.register(Commands.literal("resetWorld").executes(context -> {
            MinecraftServer server = context.getSource().getServer();

            ServerClockManager clockManager = server.clockManager();

            List.of(Level.OVERWORLD, Level.END).forEach(levelKey -> {
                ServerLevel level = server.getLevel(levelKey);
                Holder<WorldClock> clock = level.dimensionType().defaultClock().get();
                clockManager.setTotalTicks(clock, 0);
            });

            server.overworld().serverLevelData.setGameTime(0);

            server.getAllLevels().forEach(level -> {
                EnderDragonFight dragonFight = level.getDragonFight();
                if (dragonFight != null) level.getDragonFight().dragonEvent.removeAllPlayers();
                level.getDragons().forEach(dragon -> dragon.remove(Entity.RemovalReason.DISCARDED));
                level.getRaids().raidMap.forEach((integer, raid) -> raid.stop());
                try {
                    level.close();
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });

            server.forceGameTimeSynchronization();

            server.getWorldGenSettings().options().seed = WorldOptions.randomSeed();

            server.createLevels();

            Path savePath = server.getWorldPath(LevelResource.ROOT).resolve("dimensions/minecraft");

            try (InputStream input = WorldResetter.class.getResourceAsStream("/limbo_world.zip")) {
                try (ZipInputStream zip = new ZipInputStream(input)) {
                    ZipEntry entry;
                    while ((entry = zip.getNextEntry()) != null) {
                        Path target = savePath.resolve(entry.getName());
                        if (entry.isDirectory()) {
                            Files.createDirectories(target);
                        } else {
                            Files.createDirectories(target.getParent());
                            Files.copy(zip, target,  StandardCopyOption.REPLACE_EXISTING);
                        }
                        zip.closeEntry();
                    }
                }
            } catch (IOException e) {
                LOGGER.error("Failed to extract bundled Limbo dimension.", e);
                throw new RuntimeException(e);
            }

            List<ServerPlayer> players = server.getPlayerList().getPlayers();

            List.copyOf(players).forEach(player -> player.connection.handleClientCommand(new ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN)));
            players.forEach(player -> player.teleportTo(server.getLevel(limboDimension), 0.5, 2, 0.5, Set.of(), 0, 0, true));

            Set.of(savePath.resolve("overworld"), savePath.resolve("the_nether"), savePath.resolve("the_end")).forEach(dimensionPath -> {

                // Absolutely disgusting filter:
                // Formatting is screwed, paths are ./world/./dimensions/minecraft + whatever is after

                try (Stream<Path> stream = Files.walk(savePath)) {
                    stream.sorted(Comparator.reverseOrder()).filter(path -> Set.of("entities", "poi", "region").contains(dimensionPath.relativize(path).getName(0).toString())).forEach(path -> {
                        try {
                            Files.delete(path);
                        } catch (IOException e) {
                            LOGGER.error("Failed to delete file at path: {}", path, e);
                            throw new RuntimeException(e);
                        }
                    });
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });

            WorldData worldData = server.getWorldData();
            MinecraftServer.setInitialSpawn(server.getLevel(Level.OVERWORLD), worldData.overworldData(), server.getWorldGenSettings().options().generateBonusChest(), worldData.isDebugWorld(), server.getLevelLoadListener());

            LevelData.RespawnData respawn = worldData.overworldData().getRespawnData();

            server.weatherData = server.getDataStorage().get(WeatherData.TYPE);

            players.forEach(player -> {
                player.setRespawnPosition(null, false);
                player.removeAllEffects();
                player.getInventory().clearContent();
                player.getInventory().setSelectedSlot(0);
                player.setExperienceLevels(0);
                player.setExperiencePoints(0);
                player.getEnderChestInventory().clearContent();
                player.setHealth(player.getMaxHealth());
                player.getFoodData().setFoodLevel(20);
                player.getFoodData().setSaturation(5); // TODO: Fix resetting multiple times at once
                player.fallDistance = 0;
                player.clearFire();
                player.resetRecipes(server.getRecipeManager().getRecipes());
                player.getRecipeBook().sendInitialRecipeBook(player);

                BlockPos pos = player.adjustSpawnLocation(server.overworld(), respawn.pos());

                player.teleport(new TeleportTransition(server.overworld(), Vec3.atBottomCenterOf(pos), Vec3.ZERO, 0, 0, TeleportTransition.DO_NOTHING));

                server.getAdvancements().getAllAdvancements().forEach(advancement -> {
                    AdvancementProgress progress = player.getAdvancements().getOrStartProgress(advancement);
                    if (progress.hasProgress()) {
                        for (String criterion : progress.getCompletedCriteria()) {
                            player.getAdvancements().revoke(advancement, criterion);
                        }
                    }
                });

                ServerStatsCounter statsCounter = player.getStats();

                for (Stat<?> stat : statsCounter.stats.keySet()) {
                    statsCounter.setValue(player, stat, 0);
                }
            });
            return 0;
        })));
	}
}
