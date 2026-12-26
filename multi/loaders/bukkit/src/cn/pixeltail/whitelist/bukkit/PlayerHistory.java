package cn.pixeltail.whitelist.bukkit;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.zip.GZIPInputStream;

/** Worker-side read of explicit Bukkit/Paper timestamps only. No creation or directory scan. */
final class PlayerHistory implements BiConsumer<UUID,JsonObject> {
    private static final int MAX_FILE = 2 * 1024 * 1024;
    private static final int MAX_NBT = 8 * 1024 * 1024;
    private final Path level;
    PlayerHistory(Path level) { this.level = level; }

    private static byte[] read(Path path) throws IOException {
        if (!Files.isDirectory(path.getParent(), LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("No file");
        long size = Files.size(path);
        if (size <= 0 || size > MAX_FILE) throw new IOException("Invalid file length");
        byte[] buffer = new byte[(int) size];
        try (DataInputStream input = new DataInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS))) {
            input.readFully(buffer);
            if (input.read() != -1) throw new IOException("Size changed");
        }
        return buffer;
    }

    @Override public void accept(UUID id, JsonObject row) {
        if (!row.has("play_ticks") || row.get("play_ticks").isJsonNull()) try {
            byte[] bytes = read(level.resolve("stats").resolve(id + ".json"));
            JsonObject stats = new JsonParser().parse(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonElement ticks = stats.get("stat.playOneMinute");
            if (stats.has("stats")) {
                JsonObject custom = stats.getAsJsonObject("stats").getAsJsonObject("minecraft:custom");
                ticks = custom.get("minecraft:play_one_minute");
            }
            if (ticks != null && ticks.isJsonPrimitive() && ticks.getAsJsonPrimitive().isNumber()
                    && ticks.getAsString().matches("[0-9]{1,15}")) row.addProperty("play_ticks", ticks.getAsLong());
        } catch (IOException | RuntimeException ignored) { /* optional pre-1.17 counter */ }

        try {
            byte[] source = read(level.resolve("playerdata").resolve(id + ".dat"));
            ByteArrayOutputStream decoded = new ByteArrayOutputStream();
            try (InputStream input = new GZIPInputStream(new ByteArrayInputStream(source))) {
                byte[] block = new byte[8192];
                int count;
                while ((count = input.read(block)) != -1) {
                    if (decoded.size() + count > MAX_NBT) return;
                    decoded.write(block, 0, count);
                }
            }
            Fields fields = new Fields(decoded.toByteArray());
            fields.read(id);
            merge(row, fields.first, fields.login, fields.seen);
        } catch (IOException | RuntimeException ignored) { /* never use a filesystem time */ }
    }

    static void merge(JsonObject row, long first, long latest, long seen) {
        long now = System.currentTimeMillis();
        mergeTime(row, "first_join_ms", first, now, true);
        mergeTime(row, "last_join_ms", latest, now, false);
        mergeTime(row, "last_seen_ms", seen, now, false);
    }

    private static void mergeTime(JsonObject row, String name, long value, long now, boolean first) {
        if (value <= 0 || value > now) return;
        JsonElement prior = row.get(name);
        if (prior != null && !prior.isJsonNull()) {
            long previous = prior.getAsLong();
            if (previous > 0 && previous <= now) value = first ? Math.min(previous, value) : Math.max(previous, value);
        }
        row.addProperty(name, value);
    }

    private static final class Fields {
        final DataInputStream in;
        long first, login, seen;
        Long high, low;
        UUID stored;
        int remaining = 100000;
        Fields(byte[] data) { in = new DataInputStream(new ByteArrayInputStream(data)); }

        void read(UUID id) throws IOException {
            if (in.readUnsignedByte() != 10) throw new IOException("Missing NBT root");
            in.readUTF();
            tag(10, "", 0);
            if (in.read() != -1 || (stored != null && !stored.equals(id))
                    || (high != null || low != null) && (high == null || low == null || !id.equals(new UUID(high, low)))) {
                throw new IOException("Wrong player record");
            }
        }

        private void skip(long bytes) throws IOException {
            if (bytes < 0 || bytes > in.available() || in.skipBytes((int) bytes) != bytes) throw new IOException("Bad tag");
        }

        private void tag(int type, String path, int depth) throws IOException {
            if (depth > 64 || --remaining < 0) throw new IOException("NBT budget");
            switch (type) {
                case 1: skip(1); break;
                case 2: skip(2); break;
                case 3: case 5: skip(4); break;
                case 4:
                    long n = in.readLong();
                    if ("bukkit/firstPlayed".equals(path)) first = n;
                    if ("Paper/LastLogin".equals(path)) login = n;
                    if ("Paper/LastSeen".equals(path)) seen = n;
                    if ("UUIDMost".equals(path)) high = n;
                    if ("UUIDLeast".equals(path)) low = n;
                    break;
                case 6: skip(8); break;
                case 7: skip(in.readInt()); break;
                case 8: skip(in.readUnsignedShort()); break;
                case 9:
                    int inner = in.readUnsignedByte(), count = in.readInt();
                    if (count < 0 || count > remaining) throw new IOException("Invalid list");
                    for (int i = 0; i < count; i++) tag(inner, null, depth + 1);
                    break;
                case 10:
                    int child;
                    while ((child = in.readUnsignedByte()) != 0) {
                        String name = in.readUTF();
                        String nested = depth == 0 && name.indexOf('/') < 0 ? name :
                                depth == 1 && ("bukkit".equals(path) || "Paper".equals(path)) ? path + "/" + name : null;
                        tag(child, nested, depth + 1);
                    }
                    break;
                case 11:
                    int length = in.readInt();
                    if (!"UUID".equals(path)) { skip(4L * length); break; }
                    if (length != 4 || stored != null) throw new IOException("Invalid UUID");
                    stored = new UUID(in.readLong(), in.readLong());
                    break;
                case 12: skip(8L * in.readInt()); break;
                default: throw new IOException("Unknown NBT tag");
            }
        }
    }
}
