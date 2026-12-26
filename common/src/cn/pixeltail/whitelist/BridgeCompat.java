package cn.pixeltail.whitelist;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;

/** Common I/O primitives for Java 8 and the Gson already provided by the server. */
final class BridgeCompat {
    private BridgeCompat() {}

    /** The instance API also exists in Gson 2.2.4. Do not require parseString at linkage time. */
    @SuppressWarnings("deprecation")
    static JsonElement parse(String text) {
        return new JsonParser().parse(text);
    }

    /** Return at most limit bytes, including short reads, without allocating the whole file limit up front. */
    static byte[] readUpTo(InputStream in, int limit) throws IOException {
        byte[] bytes = new byte[Math.min(limit, 8192)];
        int used = 0;
        while (used < limit) {
            if (used == bytes.length) {
                bytes = Arrays.copyOf(bytes, used + Math.min(used, limit - used));
            }
            int count = in.read(bytes, used, bytes.length - used);
            if (count < 0) {
                break;
            }
            if (count == 0) {
                int single = in.read();
                if (single < 0) break;
                bytes[used++] = (byte) single;
            } else {
                used += count;
            }
        }
        return used == bytes.length ? bytes : Arrays.copyOf(bytes, used);
    }

    /** Strict UTF-8 decoding and a second size check if the file grew while opening it. */
    static String readUtf8(Path file, int limit) throws IOException {
        byte[] bytes;
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = readUpTo(in, limit + 1);
        }
        if (bytes.length > limit) {
            throw new IOException("File exceeds size limit.");
        }
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }
}
