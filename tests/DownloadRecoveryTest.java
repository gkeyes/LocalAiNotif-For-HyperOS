package io.github.internetbugs.localainotif;

import java.nio.file.Files;
import java.nio.file.Path;
import io.github.internetbugs.localainotif.ModelDownloadManager.Recovery;

public final class DownloadRecoveryTest {
    public static void main(String[] args) throws Exception {
        if (!Recovery.matchesOffset(" Bytes 12-19/20 ", 12)
                || Recovery.matchesOffset("bytes 120-199/200", 12)
                || Recovery.matchesOffset(null, 12)) throw new AssertionError("resume offset");

        Path root = Path.of(args[0]);
        Path backup = Files.createDirectories(root.resolve(".model.replaced"));
        Files.writeString(backup.resolve("weights"), "old");
        Path trash = Files.createDirectories(root.resolve(".model.part.trash-123"));
        Path current = Files.createDirectories(root.resolve(".model.part"));
        Recovery.cleanupInterruptedOperations(root.toFile());
        Path weights = root.resolve("model/weights");
        if (!Files.readString(weights).equals("old") || Files.exists(trash) || !Files.exists(current))
            throw new AssertionError("interrupted install or cancellation");

        Files.createDirectories(backup);
        Files.writeString(weights, "new");
        Recovery.cleanupInterruptedOperations(root.toFile());
        if (!Files.readString(weights).equals("new") || Files.exists(backup))
            throw new AssertionError("completed install");
        System.out.println("PASS model resume offsets, cancellation and crash recovery");
    }
}
