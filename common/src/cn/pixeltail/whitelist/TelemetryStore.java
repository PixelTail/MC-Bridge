package cn.pixeltail.whitelist;

import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.UUID;

/** Called only on bridge I/O threads. Never enumerate the world or write a vanilla file. */
final class TelemetryStore {
    private static final int MAX_STATS_BYTES = 2 * 1024 * 1024;
    private static final int MAX_RECORD_BYTES = 2048;
    private static final String[] PLAY_TIME = {"stats", "minecraft:custom", "minecraft:play_time"};
    private final Path data;
    private final Path stats;

    TelemetryStore(Path dataDir, Path statsDir) {
        data = dataDir.toAbsolutePath().normalize();
        stats = statsDir == null ? null : statsDir.toAbsolutePath().normalize();
    }

    static final class Previous {
        private final String id;
        private final String exit;

        Previous(String id, String exit) {
            this.id = id;
            this.exit = exit;
        }

        String id() { return id; }
        String exit() { return exit; }

        static final Previous UNKNOWN = new Previous(null, "unknown");
    }

    Previous previous(String identity) {
        try {
            JsonObject json = readRecord(data.resolve("instance.json"));
            if (json != null && identity.equals(json.get("server_identity").getAsString())) {
                String id = UUID.fromString(json.get("instance_id").getAsString()).toString();
                String exit = json.get("exit").getAsString();
                if ("clean".equals(exit) || "unclean".equals(exit) || "crash".equals(exit)) {
                    return new Previous(id, exit);
                }
            }
        } catch (RuntimeException malformed) {
            // A corrupt or foreign marker is not evidence of a crash.
        }
        return Previous.UNKNOWN;
    }

    void mark(String identity, String instance, long started, String exit) throws IOException {
        JsonObject json = new JsonObject();
        json.addProperty("server_identity", identity);
        json.addProperty("instance_id", instance);
        json.addProperty("started_at_ms", started);
        json.addProperty("exit", exit);
        write(data.resolve("instance.json"), json);
    }

    static final class Observation {
        private final String name;
        private final Long ticks;
        private final Long joined;
        private final Long left;

        Observation(String name, Long ticks, Long joined, Long left) {
            this.name = name;
            this.ticks = ticks;
            this.joined = joined;
            this.left = left;
        }

        String name() { return name; }
        Long ticks() { return ticks; }
        Long joined() { return joined; }
        Long left() { return left; }

        @Override
        public boolean equals(Object value) {
            if (this == value) return true;
            if (!(value instanceof Observation)) return false;
            Observation other = (Observation) value;
            return Objects.equals(name, other.name)
                    && Objects.equals(ticks, other.ticks)
                    && Objects.equals(joined, other.joined)
                    && Objects.equals(left, other.left);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, ticks, joined, left);
        }

        static final Observation NONE = new Observation(null, null, null, null);

        Observation fill(Observation older) {
            return new Observation(name != null ? name : older.name,
                    ticks != null ? ticks : older.ticks, joined != null ? joined : older.joined,
                    left != null ? left : older.left);
        }

        void put(JsonObject row, UUID id) {
            row.addProperty("uuid", id.toString());
            row.addProperty("name", name);
            row.addProperty("play_ticks", ticks);
            row.addProperty("last_join_ms", joined);
            row.addProperty("last_leave_ms", left);
        }
    }

    private Path playerPath(UUID id) {
        return data.resolve("players").resolve(id + ".json");
    }

    Observation load(String identity, UUID id) {
        try {
            JsonObject row = readRecord(playerPath(id));
            if (row != null && id.toString().equals(row.get("uuid").getAsString())
                    && identity.equals(row.get("server_identity").getAsString())) {
                String name = row.get("name").getAsString();
                if (name.matches("[A-Za-z0-9_]{1,16}")) {
                    return new Observation(name, number(row, "play_ticks", 0),
                            number(row, "last_join_ms", 1), number(row, "last_leave_ms", 1));
                }
            }
        } catch (RuntimeException malformed) {
            // Keep unrelated records usable if one record is incomplete.
        }
        return Observation.NONE;
    }

    void save(String identity, UUID id, Observation observation) throws IOException {
        JsonObject json = new JsonObject();
        json.addProperty("server_identity", identity);
        observation.put(json, id);
        write(playerPath(id), json);
    }

    private static Long number(JsonObject row, String key, long minimum) {
        if (row.has(key) && row.get(key).isJsonPrimitive() && row.getAsJsonPrimitive(key).isNumber()) {
            long value = Long.parseLong(row.get(key).getAsString());
            if (value >= minimum) {
                return value;
            }
        }
        return null;
    }

    Long playTicks(UUID id) {
        if (stats == null) {
            return null;
        }
        try {
            String text = read(stats.resolve(id + ".json"), MAX_STATS_BYTES);
            if (text != null) {
                try (JsonReader reader = new JsonReader(new StringReader(text))) {
                    Long value = readTicks(reader, 0);
                    return reader.peek() == JsonToken.END_DOCUMENT ? value : null;
                }
            }
        } catch (IOException | RuntimeException invalid) {
            // Vanilla may be midway through a save. Never turn this into a zero.
        }
        return null;
    }

    private static Long readTicks(JsonReader reader, int depth) throws IOException {
        if (depth == PLAY_TIME.length) {
            if (reader.peek() != JsonToken.NUMBER) {
                throw new IOException("Expected a numeric play time.");
            }
            long ticks = Long.parseLong(reader.nextString());
            return ticks >= 0 ? ticks : null;
        }
        reader.beginObject();
        boolean found = false;
        Long value = null;
        while (reader.hasNext()) {
            if (!PLAY_TIME[depth].equals(reader.nextName())) {
                reader.skipValue();
            } else if (found) {
                throw new IOException("Ambiguous stat.");
            } else {
                found = true;
                value = readTicks(reader, depth + 1);
            }
        }
        reader.endObject();
        return value;
    }

    private JsonObject readRecord(Path path) {
        try {
            if (Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) {
                String text = read(path, MAX_RECORD_BYTES);
                if (text != null) {
                    return BridgeCompat.parse(text).getAsJsonObject();
                }
            }
        } catch (IOException | RuntimeException invalid) {
            // Missing history is explicitly represented as null.
        }
        return null;
    }

    private static String read(Path path, int limit) throws IOException {
        if (!Files.isDirectory(path.getParent(), LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > limit) {
            return null;
        }
        try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = BridgeCompat.readUpTo(in, limit + 1);
            return bytes.length <= limit ? new String(bytes, StandardCharsets.UTF_8) : null;
        }
    }

    private void write(Path path, JsonObject json) throws IOException {
        Path directory = path.getParent();
        Files.createDirectories(data);
        if (!Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Unsafe telemetry directory.");
        }
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) {
            throw new IOException("Unsafe telemetry record.");
        }
        Path temp = Files.createTempFile(directory, ".bridge-", ".tmp");
        try {
            try (FileChannel file = FileChannel.open(temp, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = StandardCharsets.UTF_8.encode(json.toString() + "\n");
                while (buffer.hasRemaining()) {
                    file.write(buffer);
                }
                file.force(true);
            }
            try {
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
