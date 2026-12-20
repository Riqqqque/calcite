package org.calcite.bedrock;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * A short-lived, exact-name request for one verified profile. Calcite still makes
 * every access decision. Only the operator can copy the result to whitelist.json.
 */
final class WhitelistLookup {
    static final String REQUEST = "whitelist-request.txt";
    static final String RESULT = "whitelist-entry.json";
    static final String USED = "whitelist-request.used";
    private static final long WINDOW_MS = TimeUnit.MINUTES.toMillis(15);
    private final Path folder;
    private final LongSupplier clock;
    private long nextWarning = System.nanoTime();
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), Thread.ofPlatform().daemon(true).name("bedrock-lookup").factory(),
            new ThreadPoolExecutor.DiscardPolicy());

    WhitelistLookup(Path folder) {
        this(folder, System::currentTimeMillis);
    }

    WhitelistLookup(Path folder, LongSupplier clock) {
        this.folder = folder.toAbsolutePath().normalize();
        this.clock = clock;
    }

    void verified(String gamertag, long xuid, String name) {
        long login = clock.getAsLong();
        // A full queue may miss an optional lookup, but must never block a login.
        writer.execute(() -> {
            try {
                if (save(gamertag, xuid, name, login)) {
                    System.err.println("[Bedrock] Verified profile saved to plugins/bedrock_identity/whitelist-entry.json. Review it before adding it to the whitelist.");
                }
            } catch (IOException | RuntimeException failure) {
                if (warningDue(System.nanoTime())) {
                    System.err.println("[Bedrock] Cannot prepare the requested whitelist entry. Check the folder and save a fresh request.");
                }
            }
        });
    }

    // Only the lookup worker emits warnings.
    boolean warningDue(long now) {
        if (now - nextWarning < 0) return false;
        nextWarning = now + TimeUnit.MINUTES.toNanos(1);
        return true;
    }

    void close() {
        writer.shutdownNow();
    }

    private record Request(String gamertag, FileTime modified, FileTime created, Object key) {}

    private Request read(long login) throws IOException {
        long now = clock.getAsLong();
        Path request = folder.resolve(REQUEST);
        if (!Files.isRegularFile(request, LinkOption.NOFOLLOW_LINKS)
                || Files.exists(folder.resolve(RESULT), LinkOption.NOFOLLOW_LINKS)
                || !folder.equals(folder.toRealPath())) return null;
        var metadata = Files.readAttributes(request, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        long modified = metadata.lastModifiedTime().toMillis();
        if (!metadata.isRegularFile() || now < login || modified > login || modified < now - WINDOW_MS ||
                metadata.size() > 256) return null;
        byte[] input;
        try (var stream = Files.newInputStream(request, LinkOption.NOFOLLOW_LINKS)) {
            input = stream.readNBytes(257);
        }
        if (input.length != metadata.size()) return null;
        String line = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(input)).toString();
        if (line.startsWith("\ufeff")) line = line.substring(1);
        if (line.endsWith("\n")) line = line.substring(0, line.length() - 1);
        if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
        return new Request(line, metadata.lastModifiedTime(), metadata.creationTime(), metadata.fileKey());
    }

    boolean save(String gamertag, long xuid, String name, long login) throws IOException {
        if (xuid <= 0 || gamertag == null || gamertag.isBlank() || gamertag.length() > 128 ||
                gamertag.codePoints().anyMatch(Character::isISOControl) ||
                !Identity.javaName(gamertag, xuid).equals(name)) return false;
        Request request = read(login);
        if (request == null || !gamertag.equals(request.gamertag())) return false;
        // Keeping the consumed timestamp across restarts prevents a deleted result
        // from re-arming the same request. Never rename or delete the operator's file.
        Path used = folder.resolve(USED);
        if (Files.exists(used, LinkOption.NOFOLLOW_LINKS)) {
            var prior = Files.readAttributes(used, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!prior.isRegularFile() || prior.size() != 0 ||
                    prior.lastModifiedTime().toMillis() >= request.modified().toMillis()) return false;
        }

        // javaName is restricted to a dot and ASCII letters, digits, '-' or '_'.
        String entry = "{\"uuid\":\"" + new UUID(0, xuid) + "\",\"name\":\"" + name + "\"}\n";
        Path temp = Files.createTempFile(folder, ".lookup-", ".tmp");
        try {
            Files.writeString(temp, entry, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            Path stamp = Files.createTempFile(folder, ".lookup-", ".tmp");
            try {
                Files.setLastModifiedTime(stamp, request.modified());
                if (Files.getLastModifiedTime(stamp, LinkOption.NOFOLLOW_LINKS).toMillis() != request.modified().toMillis()) {
                    throw new IOException("Cannot record the request timestamp");
                }
                if (Thread.currentThread().isInterrupted() || !request.equals(read(login))) return false;
                // Record consumption first. If publication fails, a fresh request is required.
                Files.move(stamp, used, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(stamp);
            }
            if (Thread.currentThread().isInterrupted() || !request.equals(read(login))) return false;
            Files.move(temp, folder.resolve(RESULT));
        } finally {
            Files.deleteIfExists(temp);
        }
        return true;
    }
}
