package dev.voidclient.amethyst;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.Heightmap;
import org.slf4j.LoggerFactory;

/**
 * For development only: visits the places listed in the file {@code -Damethyst.debug.tour} names and photographs each.
 * A line holds dimension, biome or -, x, y, z, how to find the height, yaw, pitch, time of day and weather. The height
 * is {@code at} y, {@code surface} plus y, or {@code air}: the open space closest to y. The places found are logged, so
 * that later runs can go to exactly the same ones. {@code tourStart} is when it begins, {@code tourEach} the seconds
 * for each place.
 */
final class Tour {
    private static final String FILE = System.getProperty("amethyst.debug.tour", "");
    private static final double START = Double.parseDouble(System.getProperty("amethyst.debug.tourStart", "15"));
    private static final double EACH = Double.parseDouble(System.getProperty("amethyst.debug.tourEach", "4"));
    private static List<String> places;
    private static int visited;
    private static int taken;

    private Tour() {}

    /** Returns whether the tour is over. */
    static boolean tick(Minecraft minecraft, double elapsed) {
        if (FILE.isBlank()) return false;
        if (places == null) {
            try {
                places = Files.readAllLines(Path.of(FILE)).stream().filter(line -> !line.isBlank()).toList();
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        }
        var server = minecraft.getSingleplayerServer();
        if (server == null) return false;
        // The game writes the name of each screenshot in the chat, over the next picture.
        minecraft.gui.hud.getChat().clearMessages(false);
        if (taken < visited && elapsed >= START + visited * EACH - 0.2) {
            taken++;
            Screenshot.grab(minecraft, false);
            LoggerFactory.getLogger("Amethyst Dev Shots").info("Tour shot {} | {} | Pack: {}", taken,
                HorizonRenderer.debugLine(), ShaderPacks.status());
        }
        if (visited < places.size() && elapsed >= START + visited * EACH) {
            int number = ++visited;
            String[] place = places.get(number - 1).trim().split("\\s+");
            server.execute(() -> go(server, number, place));
        }
        return taken == places.size();
    }

    private static void go(MinecraftServer server, int number, String[] place) {
        var level = server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(place[0])));
        double x = Double.parseDouble(place[2]), y = Double.parseDouble(place[3]), z = Double.parseDouble(place[4]);
        if (!place[1].equals("-")) {
            var biome = Identifier.parse(place[1]);
            var found = level.findClosestBiome3d(holder -> holder.is(biome), BlockPos.containing(x, y, z), 6400, 32, 32);
            if (found == null) {
                LoggerFactory.getLogger("Amethyst Dev Shots").info("Tour place {}: no {}", number, place[1]);
            } else {
                x = found.getFirst().getX();
                z = found.getFirst().getZ();
                if (place[5].equals("air")) y = found.getFirst().getY();
            }
        }
        if (place[5].equals("surface")) {
            level.getChunk((int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4);
            y += level.getHeight(Heightmap.Types.MOTION_BLOCKING, (int) Math.floor(x), (int) Math.floor(z));
        } else if (place[5].equals("air")) {
            var open = open(level, BlockPos.containing(x, y, z));
            x = open.getX() + 0.5;
            y = open.getY();
            z = open.getZ() + 0.5;
        }
        var source = server.createCommandSourceStack().withSuppressedOutput();
        for (String command : new String[] {"gamemode spectator @p", "time set " + place[8], "weather " + place[9],
                String.format(Locale.ROOT, "execute in %s run tp @p %.2f %.2f %.2f %s %s", place[0], x, y, z, place[6], place[7])}) {
            server.getCommands().performPrefixedCommand(source, command);
        }
        LoggerFactory.getLogger("Amethyst Dev Shots").info(String.format(Locale.ROOT,
            "Tour place %d: %s - %.2f %.2f %.2f at %s %s %s %s", number, place[0], x, y, z, place[6], place[7], place[8], place[9]));
    }

    /** The closest place with room around it, or the start when there is none near. */
    private static BlockPos open(ServerLevel level, BlockPos start) {
        for (int radius = 0; radius <= 40; radius += 2) {
            for (int dy = -radius; dy <= radius; dy += 2) {
                for (int dx = -radius; dx <= radius; dx += 2) {
                    for (int dz = -radius; dz <= radius; dz += 2) {
                        if (Math.max(Math.abs(dy), Math.max(Math.abs(dx), Math.abs(dz))) != radius) continue;
                        var at = start.offset(dx, dy, dz);
                        if (room(level, at)) return at;
                    }
                }
            }
        }
        return start;
    }

    private static boolean room(ServerLevel level, BlockPos at) {
        for (var each : BlockPos.betweenClosed(at.offset(-2, -1, -2), at.offset(2, 3, 2))) {
            if (!level.getBlockState(each).isAir()) return false;
        }
        return true;
    }
}
