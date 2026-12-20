package org.calcite.bedrock;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

/** Warm Geyser preview 398's on-disk skull cache for the next pack. No registry mutations. */
final class HeadCache implements AutoCloseable {
    private static final int LIMIT = 256;
    private static final int BYTES = 64 * 1024;
    private static final int IHDR = 0x49484452, IDAT = 0x49444154, PLTE = 0x504c5445, IEND = 0x49454e44;
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{32,64}");
    private static final String ORIGIN = "https://textures.minecraft.net/texture/";

    @FunctionalInterface
    interface Source {
        byte[] fetch(HttpRequest request) throws IOException, InterruptedException;
    }

    private final Path directory;
    private final Source source;
    private final HashSet<String> seen = new HashSet<>();
    private final ArrayBlockingQueue<String> pending = new ArrayBlockingQueue<>(LIMIT);
    private final Thread worker = Thread.ofPlatform().name("Bedrock head cache").daemon()
            .inheritInheritableThreadLocals(false).unstarted(this::run);
    private volatile boolean stopped;
    private HttpClient client;

    HeadCache(Path folder) throws IOException {
        this(folder, null);
    }

    HeadCache(Path folder, Source source) throws IOException {
        checkDirectory(folder);
        directory = child(child(folder, "cache"), "player_skulls");
        this.source = source == null ? this::download : source;
    }

    private static void checkDirectory(Path dir) throws IOException {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS) || !dir.equals(dir.toRealPath()))
            throw new IOException("Use a real directory for the head cache");
    }

    private static Path child(Path parent, String name) throws IOException {
        Path child = parent.resolve(name);
        try {
            Files.createDirectory(child);
        } catch (FileAlreadyExistsException exists) {
            // Validate the existing directory before descending.
        }
        checkDirectory(child);
        return child;
    }

    private Path file(String hash) throws IOException {
        checkDirectory(directory);
        Path file = directory.resolve(hash + ".png");
        if (!Files.notExists(file, NOFOLLOW_LINKS) &&
                (!Files.isRegularFile(file, NOFOLLOW_LINKS) || !file.equals(file.toRealPath())))
            throw new IOException("Expected a regular skull texture");
        return file;
    }

    /** Startup only. Register learned hashes only if Geyser can reuse a complete texture. */
    boolean ready(String hash) {
        if (hash == null || !HASH.matcher(hash).matches()) return false;
        try (var in = Files.newInputStream(file(hash), NOFOLLOW_LINKS)) {
            decode(in.readNBytes(BYTES + 1), true).flush();
            return true;
        } catch (IOException | RuntimeException invalid) {
            return false;
        }
    }

    /** Call after the pack is built. A failed attempt is retried only after a restart. */
    synchronized boolean offer(String hash) {
        if (stopped || hash == null || !HASH.matcher(hash).matches() || seen.size() >= LIMIT || !seen.add(hash))
            return false;
        pending.add(hash);
        if (seen.size() == 1) worker.start();
        return true;
    }

    private void run() {
        boolean warned = false;
        try {
            while (!stopped) {
                String hash = pending.take();
                try {
                    Path target = file(hash);
                    if (ready(hash) || stopped) continue;
                    var request = HttpRequest.newBuilder(URI.create(ORIGIN + hash))
                            .timeout(Duration.ofSeconds(7)).GET().build();
                    byte[] bytes = source.fetch(request);
                    if (!stopped) publish(hash, target, decode(bytes, false));
                } catch (IOException | RuntimeException unavailable) {
                    if (!warned && !stopped) {
                        warned = true;
                        System.err.println("[Bedrock] Some learned heads could not be cached. They will be retried next start.");
                    }
                }
            }
        } catch (InterruptedException shutdown) {
            Thread.currentThread().interrupt();
        } finally {
            if (client != null) client.shutdownNow();
        }
    }

    private byte[] download(HttpRequest request) throws IOException, InterruptedException {
        if (client == null) {
            try {
                SSLContext tls = SSLContext.getInstance("TLS");
                tls.init(new KeyManager[0], null, null);
                client = HttpClient.newBuilder().sslContext(tls).proxy(HttpClient.Builder.NO_PROXY)
                        .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(3)).build();
            } catch (GeneralSecurityException error) {
                throw new IOException("Cannot initialize texture transport", error);
            }
        }
        var pending = client.sendAsync(request, HeadCache::body);
        try {
            return pending.get(8, TimeUnit.SECONDS).body();
        } catch (ExecutionException | TimeoutException error) {
            throw new IOException("Texture unavailable", error);
        } finally {
            pending.cancel(true);
        }
    }

    static HttpResponse.BodySubscriber<byte[]> body(HttpResponse.ResponseInfo response) {
        var headers = response.headers();
        long length = headers.firstValueAsLong("Content-Length").orElse(1);
        if (response.statusCode() != 200 || length <= 0 || length > BYTES ||
                !headers.firstValue("Content-Encoding").orElse("identity").equalsIgnoreCase("identity"))
            throw new IllegalArgumentException("Unexpected texture response");
        return new HttpResponse.BodySubscriber<>() {
            private final HttpResponse.BodySubscriber<byte[]> data = HttpResponse.BodySubscribers.ofByteArray();
            private Flow.Subscription subscription;
            private int room = BYTES;

            @Override public CompletionStage<byte[]> getBody() { return data.getBody(); }
            @Override public void onSubscribe(Flow.Subscription s) { subscription = s; data.onSubscribe(s); }
            @Override public void onError(Throwable error) { data.onError(error); }
            @Override public void onComplete() { data.onComplete(); }

            @Override public void onNext(List<ByteBuffer> parts) {
                for (var part : parts) {
                    if (part.remaining() > room) {
                        subscription.cancel();
                        data.onError(new IOException("Texture exceeds 64 KiB"));
                        return;
                    }
                    room -= part.remaining();
                }
                data.onNext(parts);
            }
        };
    }

    private static BufferedImage decode(byte[] data, boolean cached) throws IOException {
        // ImageIO tolerates missing end markers and damaged CRCs. Check the envelope first.
        var in = ByteBuffer.wrap(data);
        if (data.length < 45 || data.length > BYTES || in.getLong() != 0x89504e470d0a1a0aL ||
                in.getInt(8) != 13 || in.getInt(12) != IHDR) throw new IOException("Invalid PNG");
        int width = in.getInt(16), height = in.getInt(20);
        if (cached ? width != 48 || height != 16 : width != 64 || (height != 32 && height != 64))
            throw new IOException("Unexpected head dimensions");
        var crc = new CRC32();
        var pixels = new ByteArrayOutputStream(data.length);
        boolean ended = false, palette = false;
        while (true) {
            if (in.remaining() < 12) throw new IOException("Incomplete PNG");
            int length = in.getInt();
            if (length < 0 || length > in.remaining() - 8) throw new IOException("Bad PNG chunk");
            crc.reset();
            crc.update(data, in.position(), length + 4);
            int type = in.getInt();
            if (type == IDAT) {
                if (ended) throw new IOException("Nonconsecutive pixel data");
                pixels.write(data, in.position(), length);
            } else {
                if (pixels.size() > 0) ended = true;
                if (type == IHDR && in.position() != 16) throw new IOException("Duplicate header");
                if (type == PLTE) {
                    if (palette || ended) throw new IOException("Invalid PNG palette order");
                    palette = true;
                } else if ((type & 0x20000000) == 0 && type != IHDR && type != IEND)
                    throw new IOException("Unknown critical PNG chunk");
            }
            in.position(in.position() + length);
            if (in.getInt() != (int) crc.getValue()) throw new IOException("Damaged texture");
            if (type == IEND) {
                if (length != 0 || !ended || in.hasRemaining()) throw new IOException("Bad PNG ending");
                break;
            }
        }
        // A reader can stop at the final scanline before checking the zlib checksum.
        var inflater = new Inflater();
        try {
            inflater.setInput(pixels.toByteArray());
            int size = inflater.inflate(new byte[BYTES + 1]);
            if (size == 0 || size > BYTES || !inflater.finished() || inflater.getRemaining() != 0)
                throw new IOException("Invalid pixel stream");
        } catch (DataFormatException damaged) {
            throw new IOException("Invalid pixel stream", damaged);
        } finally {
            inflater.end();
        }
        var reader = ImageIO.getImageReadersByFormatName("png").next();
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
            reader.setInput(input, true, true);
            return reader.read(0);
        } finally {
            reader.dispose();
        }
    }

    private void publish(String hash, Path target, BufferedImage skin) throws IOException {
        // GeyserMC preview 398 forces the base opaque and packs sides, top and bottom
        // into two rows. The second row must preserve the overlay's transparency.
        var head = new BufferedImage(48, 16, skin.getType());
        var g = head.createGraphics();
        try {
            for (int y = 0; y < 16; y++) for (int x = 0; x < 32; x++)
                if (y >= 8 || (x >= 8 && x < 24)) skin.setRGB(x, y, skin.getRGB(x, y) | 0xff000000);
            for (int row = 0; row < 16; row += 8) {
                int x = row * 4;
                g.drawImage(skin, 0, row, 32, row + 8, x, 8, x + 32, 16, null);
                g.drawImage(skin, 32, row, 48, row + 8, x + 8, 0, x + 24, 8, null);
            }
        } finally {
            g.dispose();
            skin.flush();
        }
        if (stopped || !file(hash).equals(target)) return;
        Path temp = Files.createTempFile(directory, ".head-", ".tmp");
        try {
            try (var out = Files.newOutputStream(temp, WRITE, NOFOLLOW_LINKS);
                 var png = new MemoryCacheImageOutputStream(out)) {
                if (!ImageIO.write(head, "png", png)) throw new IOException("Missing PNG writer");
            }
            if (!stopped && file(hash).equals(target) && !ready(hash))
                Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            head.flush();
            Files.deleteIfExists(temp);
        }
    }

    @Override public void close() {
        synchronized (this) {
            if (stopped) return;
            stopped = true;
            pending.clear();
        }
        worker.interrupt();
        try {
            if (worker.isAlive() && !worker.join(Duration.ofSeconds(2)))
                System.err.println("[Bedrock] Head cache is still stopping.");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
