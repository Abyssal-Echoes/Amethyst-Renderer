package dev.voidclient.amethyst;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import java.util.Locale;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.ColumnPosArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

/**
 * {@code /amethyst pregen}, for operators of a dedicated server. Its texts are not translated, as most players do not
 * have the mod.
 */
public final class ServerCommand {
    private ServerCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, Commands.CommandSelection selection) {
        // In singleplayer the Generation page does this.
        if (selection != Commands.CommandSelection.DEDICATED) return;
        dispatcher.register(literal("amethyst").requires(Commands.hasPermission(Commands.LEVEL_ADMINS))
            .then(literal("pregen")
                .executes(ServerCommand::status)
                .then(literal("start")
                    .executes(context -> start(context, 0, false))
                    .then(argument("radius", IntegerArgumentType.integer(1, ServerGeneration.MAX_RADIUS))
                        .executes(context -> start(context, IntegerArgumentType.getInteger(context, "radius"), false))
                        .then(argument("center", ColumnPosArgument.columnPos())
                            .executes(context -> start(context, IntegerArgumentType.getInteger(context, "radius"), true)))))
                .then(literal("stop").executes(ServerCommand::stop))
                .then(literal("continue").executes(ServerCommand::resume))
                .then(literal("status").executes(ServerCommand::status))));
    }

    private static int start(CommandContext<CommandSourceStack> context, int radius, boolean center) {
        var source = context.getSource();
        var level = source.getLevel();
        int x = (int) Math.floor(source.getPosition().x());
        int z = (int) Math.floor(source.getPosition().z());
        if (center) {
            var column = ColumnPosArgument.getColumnPos(context, "center");
            x = column.x();
            z = column.z();
        }
        var terrain = ServerTerrain.of(source.getServer());
        var running = terrain == null ? null : terrain.generation();
        if (terrain == null || running != null && running.started()) {
            return fail(source, "Pre-generation is already running. Stop it with /amethyst pregen stop");
        }
        var job = terrain.generate(level, x >> 4, z >> 4, radius);
        int blockX = x;
        int blockZ = z;
        source.sendSuccess(() -> Component.literal(String.format(Locale.ROOT,
            "Generating %,d chunks in %s, %d chunks around %d, %d. See how far it is with /amethyst pregen status",
            job.total, job.state.dimension, job.state.radius, blockX, blockZ)), true);
        String note = terrain.note(job);
        if (note != null) source.sendSuccess(() -> Component.literal(note), false);
        return 1;
    }

    private static int stop(CommandContext<CommandSourceStack> context) {
        var source = context.getSource();
        var job = job(source);
        if (job == null || !job.started()) return fail(source, "Pre-generation is not running");
        job.pause(true);
        source.sendSuccess(() -> Component.literal(job.describe() + ". Go on with /amethyst pregen continue"), true);
        return 1;
    }

    private static int resume(CommandContext<CommandSourceStack> context) {
        var source = context.getSource();
        var job = job(source);
        if (job == null) return fail(source, "There is nothing to go on with. Use /amethyst pregen start");
        if (job.started()) return fail(source, "Pre-generation is already running");
        job.pause(false);
        source.sendSuccess(() -> Component.literal(job.describe()), true);
        return 1;
    }

    private static int status(CommandContext<CommandSourceStack> context) {
        var source = context.getSource();
        var terrain = ServerTerrain.of(source.getServer());
        String text = terrain == null || terrain.generation() == null ? "Pre-generation is not running"
            : terrain.describeGeneration();
        source.sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private static ServerGeneration job(CommandSourceStack source) {
        var terrain = ServerTerrain.of(source.getServer());
        return terrain == null ? null : terrain.generation();
    }

    private static int fail(CommandSourceStack source, String text) {
        source.sendFailure(Component.literal(text));
        return 0;
    }

    /** Tells the console and the operators who are online. */
    static void announce(MinecraftServer server, String text) {
        server.createCommandSourceStack().sendSuccess(() -> Component.literal(text), true);
    }
}
