package org.calcite.bedrock;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Callable;

/** Local Java status and the separate secure-profile check for Java sign-in. */
final class JavaTarget {
    private static final int MAX_STATUS = 131072;

    private static Properties selected(Path file, Set<String> keys) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.equals(file.toRealPath()) ||
                Files.size(file) > 1 << 20) throw new IOException("Expected local server settings");
        // Discard unrelated settings, including RCON and forwarding secrets.
        Properties settings = new Properties() {
            @Override public synchronized Object put(Object key, Object value) {
                if (!keys.contains(key)) return null;
                if (containsKey(key)) throw new IllegalArgumentException("Duplicate listener setting");
                return super.put(key, value);
            }
        };
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            settings.load(in);
        }
        return settings;
    }

    static Properties listingSettings(Path directory) throws IOException {
        return selected(directory.resolve("server.properties"), Set.of("max-players", "enable-status"));
    }

    static void checkSettings(Path directory, int port) throws IOException {
        var host = selected(directory.resolve("calcite.properties"), Set.of("velocity-forwarding", "local-identity-provider"));
        var game = selected(directory.resolve("server.properties"),
                Set.of("server-port", "online-mode", "enforce-secure-profile", "enable-status"));
        if (!host.getProperty("local-identity-provider", "").isBlank() ||
                !"false".equalsIgnoreCase(host.getProperty("velocity-forwarding", "false").trim()) ||
                !"true".equalsIgnoreCase(game.getProperty("online-mode", "true").trim()) ||
                !"true".equalsIgnoreCase(game.getProperty("enforce-secure-profile", "true").trim()) ||
                !"true".equalsIgnoreCase(game.getProperty("enable-status", "true").trim()) ||
                !Integer.toString(port).equals(game.getProperty("server-port", "25565").trim()))
            throw new IOException("Java mode requires the matching online Java listener");
    }

    static void verify(int port, Runnable checkStartup) throws Exception {
        checkSettings(Path.of("").toAbsolutePath().normalize(), port);
        awaitSecureStatus(() -> secure(probe(port)), checkStartup, 100);
    }

    // Calcite fetches the profile keys asynchronously. A valid response can
    // omit enforcesSecureChat until the five-second status cache refreshes.
    static void awaitSecureStatus(Callable<Boolean> probe, Runnable checkStartup, int sleepMillis) throws Exception {
        long started = System.nanoTime();
        for (int attempt = 0; attempt <= 15; attempt++) {
            checkStartup.run();
            if (probe.call()) return;
            if (attempt == 15 || System.nanoTime() - started >= 15_000_000_000L) break;
            for (int slice = 0; slice < 10; slice++) {
                checkStartup.run();
                Thread.sleep(sleepMillis);
            }
        }
        throw new IOException("Calcite has not advertised secure chat");
    }

    static JsonObject probe(int port) throws IOException {
        // A protocol 779 status request contains no player identity or credentials.
        // Calcite only advertises secure chat when online mode and its key set are active.
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 1500);
            socket.setSoTimeout(2000);
            var out = new DataOutputStream(socket.getOutputStream());
            out.writeByte(16);
            out.writeByte(0);
            out.writeByte(0x8b);
            out.writeByte(6);
            out.writeByte(9);
            out.writeBytes("127.0.0.1");
            out.writeShort(port);
            out.writeByte(1);
            out.writeByte(1);
            out.writeByte(0);
            out.flush();
            return readStatus(socket.getInputStream());
        }
    }

    private static int length(InputStream in) throws IOException {
        int value = 0;
        for (int shift = 0; shift < 21; shift += 7) {
            int part = in.read();
            if (part == -1) throw new EOFException();
            value |= (part & 127) << shift;
            if (part < 128 && value <= MAX_STATUS) return value;
        }
        throw new IOException("Invalid status length");
    }

    static boolean checkResponse(InputStream in) throws IOException {
        return secure(readStatus(in));
    }

    private static boolean secure(JsonObject status) throws IOException {
        var flag = status.get("enforcesSecureChat");
        if (flag == null) return false;
        if (flag.isJsonPrimitive() && flag.getAsJsonPrimitive().isBoolean()) return flag.getAsBoolean();
        throw new IOException("Expected secure chat flag");
    }

    static JsonObject readStatus(InputStream in) throws IOException {
        int size = length(in);
        byte[] bytes = in.readNBytes(size);
        if (bytes.length != size) throw new EOFException();
        var packet = new ByteArrayInputStream(bytes);
        if (packet.read() != 0 || length(packet) != packet.available()) throw new IOException("Invalid status packet");
        try {
            var status = JsonParser.parseString(new String(packet.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            var protocol = status.getAsJsonObject("version").getAsJsonPrimitive("protocol");
            if (protocol.isNumber() && "779".equals(protocol.getAsString())) return status;
        } catch (RuntimeException ignored) {
            // Do not print user-supplied MOTD or sample data.
        }
        throw new IOException("Expected protocol 779");
    }
}
