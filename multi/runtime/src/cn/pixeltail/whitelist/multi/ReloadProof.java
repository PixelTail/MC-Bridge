package cn.pixeltail.whitelist.multi;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;

/**
 * A plain reload reconstructs ALL objects without writing whitelist.json.
 * A remove/re-add must never borrow the old entry's ownership credential.
 * Snapshot only on a verified operation. No filesystem reads on normal ticks.
 */
final class ReloadProof {
    private static final long LIMIT = 4194304L;
    private final Object key;
    private final FileTime created;
    private final FileTime modified;
    private final long length;
    private final byte[] digest;
    private final Map<UUID, String> names;
    private final Map<UUID, Object> references = new HashMap<>();
    private final Map<String, String> owners;

    ReloadProof(Path file, Map<UUID, String> rows, Map<String, String> holders,
                BiFunction<UUID, String, Object> lookup) throws IOException {
        BasicFileAttributes attrs = attributes(file);
        key = attrs.fileKey();
        created = attrs.creationTime();
        modified = attrs.lastModifiedTime();
        length = attrs.size();
        digest = digest(file);
        names = new HashMap<>(rows);
        owners = new HashMap<>(holders);
        for (Map.Entry<UUID, String> row : rows.entrySet()) {
            Object active = lookup.apply(row.getKey(), row.getValue());
            if (active == null) throw new IOException("Incomplete native snapshot.");
            references.put(row.getKey(), active);
        }
        if (!sameFile(attributes(file))) throw new IOException("No stable whitelist revision.");
    }

    private static BasicFileAttributes attributes(Path file) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.size() > LIMIT) throw new IOException("Invalid whitelist.");
        return attrs;
    }

    private boolean sameFile(BasicFileAttributes attr) {
        // Windows can expose no fileKey. Require the creation timestamp as well
        // as exact write time and content, on every filesystem.
        return Objects.equals(key, attr.fileKey()) && created.equals(attr.creationTime())
                && modified.equals(attr.lastModifiedTime())
                && length == attr.size();
    }

    private static byte[] digest(Path file) throws IOException {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            try (InputStream stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] data = new byte[8192];
                long count = 0;
                int n;
                while ((n = stream.read(data)) != -1) {
                    count += n;
                    if (count > LIMIT) throw new IOException("Whitelist grew during read.");
                    hash.update(data, 0, n);
                }
            }
            return hash.digest();
        } catch (NoSuchAlgorithmException failure) {
            throw new IOException("No digest available.");
        }
    }

    boolean sameContent(Path file, Map<UUID, String> rows, Map<String, String> holders) throws IOException {
        return names.equals(rows) && owners.equals(holders) && sameFile(attributes(file))
                && MessageDigest.isEqual(digest, digest(file)) && sameFile(attributes(file));
    }

    boolean rebuilt(BiFunction<UUID, String, Object> lookup) {
        for (Map.Entry<UUID, String> row : names.entrySet()) {
            Object now = lookup.apply(row.getKey(), row.getValue());
            if (now == null || now == references.get(row.getKey())) return false;
        }
        return !names.isEmpty();
    }
}
