package org.calcite.bedrock;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.List;
import org.cloudburstmc.netty.channel.nethernet.signaling.AdvertisedAddresses;
import org.geysermc.geyser.api.event.connection.ConnectionRequestEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineCustomSkullsEvent;
import org.geysermc.geyser.api.network.AuthType;

public final class BridgeTest {
    private static int checks;
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        ++checks;
    }
    interface Attempt { void run() throws Exception; }
    private static void reject(Attempt attempt) throws Exception {
        try {
            attempt.run();
            throw new AssertionError("Unexpected success");
        } catch (IOException | IllegalArgumentException expected) {
            ++checks;
        }
    }

    private static void addresses(Path dir) throws Exception {
        // Pin only this test JVM to a synthetic hosts file. No public DNS or ports are used.
        check("host-map".equals(System.getProperty("jdk.net.hosts.file")), "use the offline host map");
        var external = InetAddress.getByName("198.51.100.86");
        var lan = InetAddress.getByName("192.168.255.253");
        var local = InetAddress.getByName("127.0.0.1");
        var address = new InetSocketAddress(external, 19132);
        for (var auth : List.of(AuthType.FLOODGATE, AuthType.ONLINE)) {
            var publicAccess = new PlayerAccess(PlayerAccess.Scope.PUBLIC, "auto", "auto", auth, 25565, null);
            check(publicAccess.bind.equals("0.0.0.0") && publicAccess.useStun, "public default");
            check(publicAccess.allows(external) && publicAccess.allows(lan) && publicAccess.allows(local), "public peer");
            var opening = new ConnectionRequestEvent(address, null);
            publicAccess.request(opening);
            check(opening.isCancelled(), "early request");
            publicAccess.open();
            var active = new ConnectionRequestEvent(address, null);
            publicAccess.request(active);
            check(!active.isCancelled(), "external peer");
            var cancelled = new ConnectionRequestEvent(address, null);
            cancelled.setCancelled(true);
            publicAccess.request(cancelled);
            check(cancelled.isCancelled(), "cannot reopen veto");
            publicAccess.close();
            publicAccess.request(active);
            check(active.isCancelled(), "late connection");
            for (var bad : List.of("0.0.0.0", "224.0.0.1", "255.255.255.255", "169.254.1.4", "::1"))
                check(!publicAccess.allows(InetAddress.getByName(bad)), "not IPv4 unicast");
            var network = new PlayerAccess(PlayerAccess.Scope.LAN, "127.0.0.1", "auto", auth, 25565, null);
            check(!network.useStun && !network.allows(external) && network.allows(lan), "LAN remains private");
            var device = new PlayerAccess(PlayerAccess.Scope.PUBLIC, "127.0.0.1", "auto", auth, 25565, "1");
            check(device.scope == PlayerAccess.Scope.LOCAL && !device.useStun && device.allows(local) &&
                    !device.allows(lan) && !device.allows(external), "narrowing override");
            var dns = new PlayerAccess(PlayerAccess.Scope.PUBLIC, "auto", "PLAY.EXAMPLE.TEST.", auth, 25565, null);
            check(dns.advertised.equals(List.of("192.168.255.56", "10.255.252.20")) &&
                    !dns.useStun && dns.onlyPrivateAddresses(), "custom DNS name");
            check(AdvertisedAddresses.parse(dns.advertised, 19132).size() == 2,
                    "Geyser accepts both resolved addresses");
            var shared = new PlayerAccess(PlayerAccess.Scope.PUBLIC, "auto", "100.64.0.2", auth, 25565, null);
            check(shared.onlyPrivateAddresses(), "shared carrier network");
            var manual = new PlayerAccess(PlayerAccess.Scope.PUBLIC, "auto", "192.168.255.253", auth, 25565, null);
            check(manual.onlyPrivateAddresses() && !manual.useStun, "private test advertisement");
            reject(() -> new PlayerAccess(PlayerAccess.Scope.LAN, "0.0.0.0", "auto", auth, 25565, null));
            reject(() -> new PlayerAccess(PlayerAccess.Scope.LOCAL, "127.0.0.1", "play.example.test", auth, 25565, null));
            reject(() -> new PlayerAccess(PlayerAccess.Scope.PUBLIC, "auto", "auto", auth, 25565, "0"));
        }
        reject(() -> new PlayerAccess(PlayerAccess.Scope.PUBLIC, "auto", "auto", AuthType.OFFLINE, 25565, null));
        for (String bad : List.of("localhost", "loop.example.test", "v6.example.test", "127.0.0.1",
                "203.0.113.56", "198.51.100.20", "192.0.2.18", "reserved.example.test",
                "000.1.1.1", "10.2.3", "256.0.1.4", "239.1.1.1", "play.example.test:19132",
                "user@play.example.test", "https://play.example.test", "*.example.test", "play..example.test"))
            reject(() -> PlayerAccess.resolve(bad));
    }

    private static byte[] profile(String hash) {
        String url = "https://textures.minecraft.net/texture/" + hash;
        String payload = "{\"textures\":{\"SKIN\":{\"url\":\"" + url + "\"}}}";
        return Base64.getEncoder().encode(payload.getBytes(StandardCharsets.UTF_8));
    }

    private static void heads(Path dir) throws Exception {
        String a = "a".repeat(64), b = "b".repeat(64), c = "c".repeat(64);
        var manual = HeadCatalog.load(dir);
        check(manual.hashes.isEmpty(), "new catalog");
        Files.writeString(dir.resolve("custom-heads.txt"), "\ufeff# hello\r\n" + a +
                "\nhttps://textures.minecraft.net/texture/" + a.toUpperCase() + "\n");
        manual = HeadCatalog.load(dir);
        check(manual.hashes.equals(List.of(a)), "manual URL and hash deduplication");
        reject(() -> HeadCatalog.parse("https://textures.minecraft.net.example.test/texture/" + a));
        reject(() -> HeadCatalog.parse(a + "\n" + a.substring(0, 32) + c.substring(32)));
        Path saved = dir.resolve("learned-heads.txt");
        ArrayDeque<byte[]> profiles = new ArrayDeque<>();
        profiles.add(profile(b));
        profiles.add(profile("not-a-skin"));
        try (var writer = new LearnedHeads(dir, manual, profiles::poll)) {
            writer.offer(c);
            writer.offer(b);
            writer.offer(a);
            writer.offer("not a hash");
            writer.flush();
            check(writer.catalog().hashes.equals(List.of(a, b, c)), "two sources one record");
            String text = Files.readString(saved);
            check(text.contains(b) && text.contains(c) && !text.contains(a) && !text.contains("textures.minecraft.net"),
                    "persist hashes only");
            profiles.add(profile("d".repeat(64)));
        }
        try (var next = new LearnedHeads(dir, manual, profiles::poll)) {
            var restored = next.catalog();
            check(restored.hashes.equals(List.of(a, b, c, "d".repeat(64))), "drain at shutdown and restart");
            var seen = new java.util.ArrayList<String>();
            restored.register(new GeyserDefineCustomSkullsEvent() {
                @Override public void register(String hash, SkullTextureType type) {
                    check(type == SkullTextureType.SKIN_HASH, "Geyser mapping kind");
                    seen.add(hash);
                }
            });
            check(restored.hashes.equals(seen), "Geyser got each registration once");
            Files.writeString(saved, "# owner edit\n");
            var previous = System.err;
            var failures = new java.io.ByteArrayOutputStream();
            try (var capture = new java.io.PrintStream(failures, true, StandardCharsets.UTF_8)) {
                System.setErr(capture);
                for (int i = 0; i < 513; ++i) next.offer("e".repeat(64));
                next.flush();
                next.flush();
            } finally {
                System.setErr(previous);
            }
            String warnings = failures.toString(StandardCharsets.UTF_8);
            check(warnings.contains("Some automatic heads") && warnings.contains("Cannot save learned-heads.txt"),
                    "a full queue does not hide a failed save");
            check(warnings.lines().count() == 2, "avoid repeated warning spam");
            check(Files.readString(saved).equals("# owner edit\n"), "do not overwrite edits");
        }
        check(HeadCatalog.load(dir).hashes.equals(List.of(a)), "manual list unchanged");
        try (var full = new LearnedHeads(dir, manual, profiles::poll)) {
            for (int i = 0; i < 900; i++) full.offer(String.format("%032x%032x", i, i));
            full.flush();
            check(full.catalog().hashes.size() == HeadCatalog.MAX_HEADS + 1, "bounded list");
        }
        try (var full = new LearnedHeads(dir, manual, profiles::poll)) {
            check(full.catalog().hashes.size() == HeadCatalog.MAX_HEADS + 1, "full catalog reload");
        }
    }

    private static ByteArrayInputStream status(String value) {
        byte[] json = value.getBytes(StandardCharsets.UTF_8);
        byte[] frame = new byte[json.length + 3];
        frame[0] = (byte)(json.length + 2);
        frame[2] = (byte)json.length;
        System.arraycopy(json, 0, frame, 3, json.length);
        return new ByteArrayInputStream(frame);
    }

    private static void playerCounts(Path dir) throws Exception {
        Path properties = dir.resolve("server.properties");
        Files.writeString(properties, "max-players=7\nenable-status=false\nmotd=Private\n");
        var settings = JavaTarget.listingSettings(dir);
        check(settings.size() == 2 && !settings.containsKey("motd"), "only read listing settings");
        var listing = new PlayerCounts(25565, settings);
        var original = LanDiscovery.advertisement("Custom", "Survival", 2, 100);
        var corrected = listing.apply(original);
        check(corrected.playerCount() == 2 && corrected.maxPlayerCount() == 7 &&
                        corrected.serverName().equals(original.serverName()) &&
                        corrected.levelName().equals(original.levelName()) && corrected.onlineAuth() &&
                        !corrected.selfSignedAuth() && corrected.nonce().equals(original.nonce()),
                "configured limit with status disabled, preserving Bedrock metadata");
        check(listing.apply(null) == null, "keep a suppressed reply suppressed");
        for (String value : List.of("", "invalid", "2147483648")) {
            Files.writeString(properties, "max-players=" + value);
            check(new PlayerCounts(25565, JavaTarget.listingSettings(dir)).current(0).maximum() == 20,
                    "Calcite default for an invalid limit");
        }
        var live = new PlayerCounts(25565, new java.util.Properties());
        check(live.current(0).maximum() == 20, "missing limit");
        String prefix = "{\"version\":{\"protocol\":779},\"players\":";
        for (int[] pair : List.of(new int[]{0, 7}, new int[]{7, 7}, new int[]{8, 7},
                new int[]{0, 0}, new int[]{15, 256})) {
            int online = pair[0], max = pair[1];
            live.update(JavaTarget.readStatus(status(prefix + "{\"online\":" + online + ",\"max\":" + max + "}}")));
            var result = live.apply(original);
            check(result.playerCount() == online && result.maxPlayerCount() == max, "exact Java counts");
            check(live.current(0).equals(new PlayerCounts.Counts(online, max)), "LAN uses the same snapshot");
        }
        for (String bad : List.of("null", "{}", "{\"max\":3}", "{\"online\":-1,\"max\":4}",
                "{\"online\":3,\"max\":-1}", "{\"online\":1,\"max\":1.5}", "{\"online\":0,\"max\":2147483648}",
                "{\"online\":1,\"max\":\"7\"}")) {
            live.update(JavaTarget.readStatus(status(prefix + bad + "}")));
            check(live.current(0).equals(new PlayerCounts.Counts(15, 256)), "keep last complete counts");
        }
    }

    private static void javaMode(Path dir) throws Exception {
        Path host = dir.resolve("calcite.properties"), game = dir.resolve("server.properties");
        Files.writeString(host, "velocity-forwarding=false\n");
        Files.writeString(game, "server-port=25570\nonline-mode=true\n");
        JavaTarget.checkSettings(dir, 25570);
        reject(() -> JavaTarget.checkSettings(dir, 25565));
        for (String setting : List.of("online-mode=false", "enforce-secure-profile=false", "enable-status=false",
                "online-mode=true\nonline-mode=false")) {
            Files.writeString(game, setting + "\n");
            reject(() -> JavaTarget.checkSettings(dir, 25565));
        }
        Files.writeString(game, "");
        for (String setting : List.of("velocity-forwarding=true", "local-identity-provider=bedrock_identity")) {
            Files.writeString(host, setting + "\n");
            reject(() -> JavaTarget.checkSettings(dir, 25565));
        }
        String status = "{\"version\":{\"protocol\":779},\"enforcesSecureChat\":true}";
        check(JavaTarget.checkResponse(status(status)), "secure status");
        String noKeys = "{\"version\":{\"protocol\":779}}";
        check(!JavaTarget.checkResponse(status(noKeys)), "keys still loading");
        check(!JavaTarget.checkResponse(status(status.replace("true", "false"))), "insecure status");
        int[] probes = {0};
        JavaTarget.awaitSecureStatus(() -> JavaTarget.checkResponse(status(++probes[0] < 12 ? noKeys : status)),
                () -> {}, 0);
        check(probes[0] == 12, "wait through two cached status replies");
        probes[0] = 0;
        reject(() -> JavaTarget.awaitSecureStatus(() -> { probes[0]++; return false; }, () -> {}, 0));
        check(probes[0] == 16, "never start insecurely");
        probes[0] = 0;
        reject(() -> JavaTarget.awaitSecureStatus(() -> {
            probes[0]++;
            return JavaTarget.checkResponse(status(status.replace("779", "778")));
        }, () -> {}, 0));
        check(probes[0] == 1, "wrong protocol is final");
        probes[0] = 0;
        try {
            JavaTarget.awaitSecureStatus(() -> { probes[0]++; return false; }, () -> {
                if (probes[0] > 0) throw new java.util.concurrent.CancellationException();
            }, 0);
            throw new AssertionError("startup survived stop");
        } catch (java.util.concurrent.CancellationException stopped) {
            check(probes[0] == 1, "stop between status probes");
        }
        for (String json : List.of("{}", "false", status.replace("779", "778"),
                status.replace("true", "\"true\""))) reject(() -> JavaTarget.checkResponse(status(json)));
        reject(() -> JavaTarget.checkResponse(new ByteArrayInputStream(new byte[] {50, 0, 3, 2})));
        try {
            Class.forName("org.calcite.bedrock.Identity");
            throw new AssertionError("Bridge-only test included Identity");
        } catch (ClassNotFoundException expected) { ++checks; }
        String fields = "auto\n19132\npublic\nTest\nClient\njava\nauto\nfalse\nfalse\n19133\ntrue";
        Bootstrap.configure(fields.getBytes(StandardCharsets.UTF_8));
        reject(() -> Bootstrap.configure(fields.replace("java", "offline").getBytes(StandardCharsets.UTF_8)));
        for (int state = 0; state < 16; state++) {
            boolean idle = BridgeMenu.idle((state & 1) != 0, (state & 2) != 0, (state & 4) != 0, (state & 8) != 0);
            check(idle == (state == 0), "skip welcome during form, dialog or inventory");
        }
        String text = BridgeMenu.details(AuthType.FLOODGATE, "TOUCH", 45, 8, 7, true);
        check(!text.contains("read-only"), "Xbox relay");
        check(BridgeMenu.details(AuthType.ONLINE, "TOUCH", 15, 8, 8, false).contains("read-only"),
                "Java chat notice");
        check(text.contains("45 ms") && text.contains("7 chunks") && text.contains("/geyser bridge"), "device panel");
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Path.of("").toAbsolutePath(), "bridge-check-");
        try {
            addresses(dir);
            heads(dir);
            playerCounts(dir);
            javaMode(dir);
        } finally {
            try (var files = Files.list(dir)) {
                for (var file : files.toList()) Files.delete(file);
            }
            Files.delete(dir);
        }
        System.out.println("Passed " + checks + " bridge checks with no identity plugin");
    }
}
