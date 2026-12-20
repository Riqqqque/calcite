package org.calcite.bedrock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Only texture hashes survive a restart. Player identities, coordinates and profiles do not. */
final class LearnedHeads implements AutoCloseable {
    private static final Pattern HASH = Pattern.compile("[a-f0-9]{32,64}");
    private final Path path;
    private final Supplier<byte[]> poll;
    private final LinkedHashMap<String, String> known = new LinkedHashMap<>();
    private final LinkedHashMap<String, String> learned = new LinkedHashMap<>();
    private final ArrayBlockingQueue<String> pending = new ArrayBlockingQueue<>(512);
    private byte[] previous;
    private boolean dirty;
    private volatile boolean overflow;
    private boolean warnedOverflow;
    private boolean warnedSave;
    private ScheduledFuture<?> worker;
    private HeadCache cache;
    private boolean stopped;

    LearnedHeads(Path folder, HeadCatalog manual, Supplier<byte[]> poll) throws IOException {
        this.poll = poll;
        path = folder.resolve("learned-heads.txt");
        for (var hash : manual.hashes) known.put(hash.substring(0, 32), hash);
        previous = read();
        if (previous != null) {
            for (var hash : HeadCatalog.parse(new String(previous, StandardCharsets.US_ASCII))) add(hash);
            dirty = false;
        }
    }

    HeadCatalog catalog() {
        return new HeadCatalog(List.copyOf(known.values()));
    }

    // Geyser fetches missing skins synchronously during startup. Manual entries
    // are operator-supplied. An observed head must never add a network wait.
    HeadCatalog prepare(HeadCache cache) {
        if (this.cache != null || stopped) throw new IllegalStateException("Head cache already set");
        this.cache = cache;
        return new HeadCatalog(known.values().stream().filter(hash ->
                !learned.containsKey(hash.substring(0, 32)) || cache.ready(hash)).toList());
    }

    // Called on a client packet thread. Never perform IO or wait for the writer.
    void offer(String hash) {
        if (hash != null && hash.length() <= 64 && !pending.offer(hash)) overflow = true;
    }

    synchronized void start(ScheduledExecutorService executor) {
        if (worker != null || stopped) throw new IllegalStateException("Head writer already started");
        // The pack builder removes unregistered files. Start warming only after
        // it has finished, including any textures left pending at shutdown.
        if (cache != null) learned.values().forEach(cache::offer);
        worker = executor.scheduleWithFixedDelay(this::flush, 1, 1, TimeUnit.SECONDS);
    }

    private byte[] read() throws IOException {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !path.equals(path.toRealPath()))
            throw new IOException("Use a regular learned-heads.txt file");
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(65537);
            if (bytes.length > 65536) throw new IOException("learned-heads.txt exceeds 64 KiB");
            return bytes;
        }
    }

    private void add(String hash) {
        if (hash == null || !HASH.matcher(hash).matches()) return;
        String prefix = hash.substring(0, 32);
        String existing = known.get(prefix);
        if (existing != null) {
            if (!existing.equals(hash)) overflow = true;
            return;
        }
        if (learned.size() >= HeadCatalog.MAX_HEADS) {
            overflow = true;
            return;
        }
        known.put(prefix, hash);
        learned.put(prefix, hash);
        dirty = true;
        if (cache != null && worker != null && !worker.isCancelled()) cache.offer(hash);
    }

    synchronized void flush() {
        if (stopped) return;
        try {
            // Both sources are bounded. Bursts cannot keep this task running indefinitely.
            for (int count = 0; count < 128; ++count) {
                byte[] profile = poll.get();
                if (profile == null) break;
                add(HeadObserver.hashFromProfile(new String(profile, StandardCharsets.US_ASCII)));
            }
            for (int count = 0; count < 512; ++count) {
                String hash = pending.poll();
                if (hash == null) break;
                add(hash);
            }
            if (overflow && !warnedOverflow) {
                warnedOverflow = true;
                System.err.println("[Bedrock] Some automatic heads could not be added. Check the 256-head limit and custom-heads.txt.");
            }
            if (dirty) save();
        } catch (IOException | RuntimeException error) {
            if (!warnedSave)
                System.err.println("[Bedrock] Cannot save learned-heads.txt. Check file permissions and edits while running.");
            warnedSave = true;
        }
    }

    private void save() throws IOException {
        String header = "# Automatic Bedrock heads. Edit only while Calcite is stopped.\n";
        byte[] next = (header + String.join("\n", learned.values()) + "\n").getBytes(StandardCharsets.US_ASCII);
        Path file = Files.createTempFile(path.getParent(), ".heads-", ".tmp");
        try {
            Files.write(file, next, LinkOption.NOFOLLOW_LINKS);
            if (!Arrays.equals(previous, read())) throw new IOException("The head list changed");
            Files.move(file, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            previous = next;
            warnedSave = false;
            dirty = false;
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Override public synchronized void close() {
        if (stopped) return;
        if (worker != null) worker.cancel(false);
        flush();
        stopped = true;
        pending.clear();
        if (cache != null) cache.close();
    }
}
