package org.calcite.bedrock;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;

/** All transport is synthetic. No Geyser runtime, server or listener is needed. */
public final class HeadCacheTest {
    private static final String A = "ab".repeat(32);
    private static final String B = "cd".repeat(16);
    private static final String STOP = "f".repeat(64);
    private static final String URL = "https://textures.minecraft.net/texture/";
    private static int checks;

    private static void check(boolean good, String why) {
        if (!good) throw new AssertionError(why);
        ++checks;
    }

    private static void waitFor(CountDownLatch signal) throws InterruptedException {
        check(signal.await(4, TimeUnit.SECONDS), "worker timed out");
    }

    private static String hash(int n) { return "%064x".formatted(n); }

    static byte[] skin(int height, int type) throws IOException {
        var image = new BufferedImage(64, height, type);
        for (int y = 0; y < height; y++) for (int x = 0; x < 64; x++) {
            int alpha = x < 32 || x % 5 == 0 ? 0 : x % 5 == 1 ? 127 : 255;
            image.setRGB(x, y, (alpha << 24) | ((x + 1) << 16) | ((y + 1) << 8) | 123);
        }
        var data = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "png", data)) throw new IOException("PNG unavailable");
        return data.toByteArray();
    }

    private static Path output(Path root, String id) {
        return root.resolve("cache/player_skulls").resolve(id + ".png");
    }

    private static String key(HttpRequest request) {
        String location = request.uri().toString();
        if (!location.startsWith(URL) || !"GET".equals(request.method()) || !request.headers().map().isEmpty()
                || request.timeout().isEmpty() || request.uri().getUserInfo() != null) throw new AssertionError("endpoint");
        return location.substring(URL.length());
    }

    private static void noTemps(Path root) throws IOException {
        try (var names = Files.list(output(root, A).getParent())) {
            check(names.noneMatch(path -> path.toString().endsWith(".tmp")), "temporary file survived");
        }
    }

    private static byte[] badChunk(byte[] png, boolean truncate) {
        var bytes = ByteBuffer.wrap(png);
        int index = 8;
        while (bytes.getInt(index + 4) != 0x49444154) index += 12 + bytes.getInt(index);
        int length = bytes.getInt(index);
        int end = index + 12 + length;
        if (bytes.getInt(end + 4) != 0x49454e44) throw new AssertionError("expected a single data chunk");
        var out = ByteBuffer.allocate(png.length + (truncate ? -4 : 12));
        int marker;
        if (truncate) {
            // Omit the zlib integrity word, but make the outer PNG CRC consistent.
            out.put(png, 0, index).putInt(length - 4);
            marker = out.position();
            out.put(png, index + 4, length);
        } else {
            out.put(png, 0, end).putInt(0);
            marker = out.position();
            out.putInt(0x42584144); // Unknown critical chunk.
        }
        var crc = new CRC32();
        crc.update(out.array(), marker, out.position() - marker);
        out.putInt((int) crc.getValue()).put(png, end, png.length - end);
        return out.array();
    }

    private static void lifecycle(Path dir, byte[] modern, byte[] legacy) throws Exception {
        var requests = new ArrayList<String>();
        var gate = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        Thread caller = Thread.currentThread();
        HeadCache.Source source = request -> {
            String name = key(request);
            if (caller == Thread.currentThread()) throw new AssertionError("ran inline");
            requests.add(name);
            if (name.equals(STOP)) {
                gate.countDown();
                try { new CountDownLatch(1).await(); }
                catch (InterruptedException shutdown) { finished.countDown(); }
            }
            return name.equals(B) ? legacy : modern;
        };
        var cache = new HeadCache(dir, source);
        try (cache) {
            check(requests.isEmpty(), "constructor made a request");
            for (String bad : new String[]{null, "", A.toUpperCase(), URL + A, "../" + A, A + "0", B.substring(1),
                    A + "\n", "file://" + B, "https://other.invalid/" + A, A.substring(0, 40) + "/../../unsafe"})
                check(!cache.ready(bad) && !cache.offer(bad), "unsafe input");
            check(!cache.ready(A) && requests.isEmpty(), "uncached startup");
            check(cache.offer(A) && !cache.offer(A) && cache.offer(B) && cache.offer(STOP), "initial offers");
            waitFor(gate);
            check(cache.ready(A) && cache.ready(B), "atomic cache visibility");
            var original = Files.readAllBytes(output(dir, A));
            for (boolean truncate : new boolean[]{false, true}) {
                Files.write(output(dir, hash(42)), badChunk(original, truncate));
                check(!cache.ready(hash(42)), truncate ? "zlib checksum omitted" : "unknown critical PNG chunk");
            }
            Files.delete(output(dir, hash(42)));
            check(requests.equals(List.of(A, B, STOP)), "only two texture requests plus sentinel");
            check(!cache.offer(A), "duplicate after success");
            var image = ImageIO.read(output(dir, A).toFile());
            check(image.getWidth() == 48 && image.getHeight() == 16, "pack shape");
            var skin = ImageIO.read(new ByteArrayInputStream(modern));
            for (int y = 0; y < 16; y++) for (int x = 0; x < 48; x++) {
                int sx = (x < 32 ? x : x - 24) + (y < 8 ? 0 : 32);
                int sy = (x < 32 ? 8 : 0) + y % 8;
                int pixel = skin.getRGB(sx, sy);
                int actual = image.getRGB(x, y);
                if (y < 8) check(actual == (pixel | 0xff000000), "base color/alpha");
                else if (pixel >>> 24 == 255) check(actual == pixel, "opaque overlay");
                else check(actual >>> 24 == pixel >>> 24, "overlay alpha");
            }
        }
        cache.close();
        check(finished.getCount() == 0 && !cache.offer(hash(5)), "worker stopped");
        check(!Files.exists(output(dir, STOP)), "late response published");
        noTemps(dir);
        byte[] first = Files.readAllBytes(output(dir, A));
        var next = new CountDownLatch(1);
        try (var restarted = new HeadCache(dir, request -> {
            if (!key(request).equals(STOP)) throw new AssertionError("cached head downloaded again");
            next.countDown();
            throw new InterruptedException();
        })) {
            check(restarted.ready(A) && restarted.ready(B), "restart");
            check(restarted.offer(A) && restarted.offer(B) && restarted.offer(STOP), "restart offers");
            waitFor(next);
            check(Arrays.equals(first, Files.readAllBytes(output(dir, A))), "warm file changed");
        }
    }

    private static void failures(Path dir, byte[] skin) throws Exception {
        var broken = new HashMap<String, byte[]>();
        broken.put(hash(1), Arrays.copyOf(skin, skin.length - 1));
        broken.put(hash(2), Arrays.copyOf(skin, skin.length + 1));
        broken.put(hash(3), "not an image".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        broken.put(hash(4), Arrays.copyOf(skin, 65537));
        byte[] crc = skin.clone();
        crc[crc.length - 1] ^= 1;
        broken.put(hash(5), crc);
        byte[] huge = skin.clone();
        ByteBuffer.wrap(huge).putInt(16, Integer.MAX_VALUE);
        broken.put(hash(6), huge);
        broken.put(hash(7), skin(16, BufferedImage.TYPE_INT_ARGB));
        broken.put(hash(8), new byte[0]);
        var gate = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (var cache = new HeadCache(dir, request -> {
            var id = key(request);
            calls.incrementAndGet();
            if (id.equals(STOP)) { gate.countDown(); throw new InterruptedException(); }
            if (id.equals(hash(9))) throw new IOException("offline");
            if (id.equals(hash(10))) throw new IllegalArgumentException("denied");
            return broken.getOrDefault(id, skin);
        })) {
            Files.write(output(dir, A), crc);
            check(!cache.ready(A), "damaged entry accepted");
            Files.createDirectory(output(dir, B));
            check(!cache.ready(B) && cache.offer(B), "bad target");
            for (int n = 1; n <= 10; n++) check(cache.offer(hash(n)) && !cache.offer(hash(n)), "duplicate failure");
            check(cache.offer(A) && cache.offer(STOP), "recovery queue");
            waitFor(gate);
            for (int n = 1; n <= 10; n++) check(!Files.exists(output(dir, hash(n))), "bad skin published");
            check(calls.get() == 12 && cache.ready(A), "unsafe destination fetched, or recovery failed");
            check(!cache.offer(hash(9)), "retried failed request");
        }
        noTemps(dir);
    }

    private static void saturation(Path dir, byte[] skin) throws Exception {
        var blocked = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var accepted = new AtomicInteger();
        var active = new AtomicReference<Thread>();
        try (var cache = new HeadCache(dir, request -> {
            active.set(Thread.currentThread());
            calls.incrementAndGet();
            blocked.countDown();
            new CountDownLatch(1).await();
            return skin;
        })) {
            var threads = new ArrayList<Thread>();
            for (int i = 0; i < 4; i++) threads.add(Thread.ofPlatform().start(() -> {
                for (int k = 0; k < 256; k++) if (cache.offer(hash(k))) accepted.incrementAndGet();
            }));
            for (var thread : threads) thread.join();
            waitFor(blocked);
            check(accepted.get() == 256 && !cache.offer(hash(257)), "cap or duplicate race");
            check(!cache.ready(hash(0)), "partial download visible");
        }
        check(calls.get() == 1 && !active.get().isAlive(), "shutdown failed to discard queue");
        noTemps(dir);
    }

    private static void paths(Path dir) throws Exception {
        Path outside = Files.createDirectory(dir.resolve("outside"));
        Path invalid = Files.createDirectory(dir.resolve("invalid"));
        Files.writeString(invalid.resolve("cache"), "untouched");
        for (var unsafe : List.of(invalid, outside.resolve(".."), dir.resolve("absent"))) {
            try (var bad = new HeadCache(unsafe)) {
                throw new AssertionError("rejected directory opened " + bad);
            } catch (IOException expected) { ++checks; }
        }
        check(Files.readString(invalid.resolve("cache")).equals("untouched"), "file overwritten");
        Path link = dir.resolve("cache");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (IOException | UnsupportedOperationException denied) {
            System.out.println("Symlink creation unavailable. No symlink result.");
            return;
        }
        try {
            try (var bad = new HeadCache(dir)) {
                throw new AssertionError("linked directory opened " + bad);
            } catch (IOException expected) { ++checks; }
            check(!Files.exists(outside.resolve("player_skulls")), "followed a link");
        } finally {
            Files.delete(link);
        }
    }

    private record Response(int statusCode, HttpHeaders headers) implements HttpResponse.ResponseInfo {
        Response(int status, Map<String, List<String>> values) {
            this(status, HttpHeaders.of(values, (k, v) -> true));
        }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    private static void responses() throws Exception {
        for (var response : List.of(new Response(301, Map.of()), new Response(302, Map.of()),
                new Response(307, Map.of()), new Response(308, Map.of()), new Response(404, Map.of()),
                new Response(200, Map.of("Content-Length", List.of("0"))),
                new Response(200, Map.of("Content-Length", List.of("-1"))),
                new Response(200, Map.of("Content-Length", List.of("65537"))),
                new Response(200, Map.of("Content-Encoding", List.of("gzip"))))) {
            try {
                HeadCache.body(response);
                throw new AssertionError("bad response allowed");
            } catch (IllegalArgumentException expected) { ++checks; }
        }
        for (int total : List.of(65536, 65537)) {
            var body = HeadCache.body(new Response(200, Map.of()));
            var canceled = new AtomicInteger();
            body.onSubscribe(new Flow.Subscription() {
                @Override public void request(long n) { }
                @Override public void cancel() { canceled.incrementAndGet(); }
            });
            body.onNext(List.of(ByteBuffer.allocate(32768)));
            body.onNext(List.of(ByteBuffer.allocate(8192), ByteBuffer.allocate(total - 40960)));
            if (total == 65536) body.onComplete();
            try {
                byte[] value = body.getBody().toCompletableFuture().get(1, TimeUnit.SECONDS);
                check(value.length == 65536 && total == 65536 && canceled.get() == 0, "response limit");
            } catch (ExecutionException expected) {
                check(total == 65537 && expected.getCause() instanceof IOException && canceled.get() > 0, "not canceled");
            }
        }
    }

    private static void restart(Path dir, byte[] image) throws Exception {
        var manual = new HeadCatalog(List.of("1".repeat(64)));
        var counter = new AtomicInteger();
        var gate = new CountDownLatch(1);
        Files.writeString(dir.resolve("learned-heads.txt"), A + "\n");
        try (var executor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
             var cache = new HeadCache(dir, request -> {
                 if (key(request).equals(STOP)) {
                     gate.countDown();
                     new CountDownLatch(1).await();
                 }
                 counter.incrementAndGet();
                 return image;
             });
             var heads = new LearnedHeads(dir, manual, () -> null)) {
            check(heads.prepare(cache).hashes.equals(manual.hashes), "do not fetch missing learned heads on start");
            check(counter.get() == 0, "preparation stays offline");
            heads.start(executor);
            heads.offer(A);
            heads.offer(B);
            heads.offer(B);
            heads.flush();
            cache.offer(STOP);
            waitFor(gate);
            check(counter.get() == 2 && cache.ready(A) && cache.ready(B), "deduplicated refresh and placement");
        }
        try (var cache = new HeadCache(dir, request -> { throw new AssertionError("unexpected reload"); });
             var heads = new LearnedHeads(dir, manual, () -> null)) {
            check(heads.prepare(cache).hashes.equals(List.of("1".repeat(64), A, B)),
                    "include both complete textures on restart");
        }
        Files.write(output(dir, A), new byte[] {1, 2});
        try (var cache = new HeadCache(dir, request -> { throw new AssertionError("unexpected download"); });
             var heads = new LearnedHeads(dir, manual, () -> null)) {
            check(heads.prepare(cache).hashes.equals(List.of("1".repeat(64), B)), "defer incomplete textures");
            check(heads.catalog().hashes.contains(A), "preserve missing registrations for retry");
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("head-cache-");
        ImageIO.setUseCache(false);
        byte[] modern = skin(64, BufferedImage.TYPE_INT_ARGB);
        byte[] legacy = skin(32, BufferedImage.TYPE_INT_RGB);
        lifecycle(Files.createDirectory(root.resolve("life")), modern, legacy);
        failures(Files.createDirectory(root.resolve("errors")), modern);
        saturation(Files.createDirectory(root.resolve("full")), modern);
        paths(Files.createDirectory(root.resolve("paths")));
        restart(Files.createDirectory(root.resolve("restart")), modern);
        responses();
        System.out.println("Offline head cache passed " + checks + " checks.");
    }
}
