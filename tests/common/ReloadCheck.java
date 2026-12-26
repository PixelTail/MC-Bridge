package cn.pixeltail.whitelist.multi;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Regression checks for in-place reload versus a hand-replaced entry. */
public final class ReloadCheck {
    private static void require(boolean value) {
        if (!value) throw new AssertionError("Reload evidence mismatch.");
    }

    public static void main(String[] args) throws Exception {
        Path file = Files.createTempFile(Paths.get(args[0]), "list", ".json");
        UUID holder = UUID.randomUUID();
        UUID neighbor = UUID.randomUUID();
        Map<UUID, String> names = new HashMap<>();
        names.put(holder, "One");
        names.put(neighbor, "Two");
        Map<UUID, Object> refs = new HashMap<>();
        refs.put(holder, new Object());
        refs.put(neighbor, new Object());
        Map<String, String> owners = new HashMap<>();
        owners.put(holder.toString(), UUID.randomUUID().toString());
        byte[] content = "[1,2]".getBytes(StandardCharsets.US_ASCII);
        Files.write(file, content);
        FileTime initially = Files.getLastModifiedTime(file);
        ReloadProof proof = new ReloadProof(file, names, owners, (id, name) -> refs.get(id));
        require(proof.sameContent(file, names, owners));
        require(!proof.rebuilt((id, name) -> refs.get(id)));
        refs.put(holder, new Object());
        require(!proof.rebuilt((id, name) -> refs.get(id)));
        refs.put(neighbor, new Object());
        require(proof.rebuilt((id, name) -> refs.get(id)));
        require(!proof.rebuilt((id, name) -> null));
        names.put(holder, "AnotherName");
        require(!proof.sameContent(file, names, owners));
        names.put(holder, "One");
        String previous = owners.put(holder.toString(), UUID.randomUUID().toString());
        require(!proof.sameContent(file, names, owners));
        owners.put(holder.toString(), previous);
        Files.setLastModifiedTime(file, FileTime.fromMillis(initially.toMillis() + 4000));
        require(!proof.sameContent(file, names, owners));
        Files.write(file, "[1,3]".getBytes(StandardCharsets.US_ASCII));
        Files.setLastModifiedTime(file, initially);
        require(!proof.sameContent(file, names, owners));
        System.out.println("PASS reload evidence, replacement, mutation, timestamp and owner changes");
    }
}
