package cn.pixeltail.whitelist.bukkit;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import org.bukkit.Server;
import org.bukkit.World;

/** Resolve exactly one active save layout. Never probe a second world or an older directory on a miss. */
final class WorldFiles {
    final Path stats;
    final Path data;

    private WorldFiles(Path stats, Path data) {
        this.stats = stats;
        this.data = data;
    }

    static WorldFiles at(Path root, String version) throws IOException {
        Path level = root.toAbsolutePath().normalize();
        if (version.matches("1\\.[0-9]+(?:\\.[0-9]+)?")) {
            return new WorldFiles(level.resolve("stats"), level.resolve("playerdata"));
        }
        if (version.matches("(?:2[6-9]|[3-9][0-9])\\.[0-9]+(?:\\.[0-9]+)?")) {
            Path players = level.resolve("players");
            if (Files.isSymbolicLink(players)) throw new IOException("Unknown player data location");
            return new WorldFiles(players.resolve("stats"), players.resolve("data"));
        }
        throw new IOException("Unknown save layout");
    }

    static WorldFiles active(Server server) throws ReflectiveOperationException, IOException {
        String version = server.getBukkitVersion().split("[-+]|\\.build\\.", 2)[0];
        Method levelDirectory = Roster.optional(server.getClass(), "getLevelDirectory");
        if (levelDirectory != null) {
            // Since 26.1 Bukkit may return a per-dimension world folder. The
            // server-level directory owns the player records for all dimensions.
            return at((Path) levelDirectory.invoke(server), version);
        }
        // Mojang-mapped servers expose the actual paths for BOTH records.
        Object dedicated = server.getClass().getMethod("getServer").invoke(server);
        for (Method method : dedicated.getClass().getMethods()) {
            if (!method.getName().equals("getWorldPath") || method.getParameterCount() != 1 ||
                    method.getReturnType() != Path.class) continue;
            Class<?> resource = method.getParameterTypes()[0];
            if (!resource.getName().equals("net.minecraft.world.level.storage.LevelResource")) continue;
            Path stats = (Path) method.invoke(dedicated, resource.getField("PLAYER_STATS_DIR").get(null));
            Path data = (Path) method.invoke(dedicated, resource.getField("PLAYER_DATA_DIR").get(null));
            return paired(stats, data, version);
        }
        if (!version.startsWith("1.") || server.getWorlds().isEmpty()) throw new IOException("No active level directory");
        World main = server.getWorlds().get(0);
        if (main.getEnvironment() != World.Environment.NORMAL) throw new IOException("No primary world");
        return at(main.getWorldFolder().toPath(), version);
    }

    static WorldFiles paired(Path stats, Path data, String version) throws IOException {
        stats = stats.toAbsolutePath().normalize();
        data = data.toAbsolutePath().normalize();
        Path root = stats.getParent();
        if (root != null && !version.startsWith("1.")) root = root.getParent();
        if (root == null) throw new IOException("Missing world root");
        WorldFiles paths = at(root, version);
        if (!paths.stats.equals(stats) || !paths.data.equals(data)) throw new IOException("Inconsistent player paths");
        return paths;
    }
}
