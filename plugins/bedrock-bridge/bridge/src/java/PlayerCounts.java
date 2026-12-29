package org.calcite.bedrock;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.cloudburstmc.netty.channel.nethernet.signaling.MotdProvider;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetHTTPServerSignaling;
import org.cloudburstmc.netty.channel.nethernet.signaling.PongData;
import org.geysermc.geyser.GeyserImpl;
import org.geysermc.geyser.network.bedrock.nethernet.NetherNetServer;

/** One Java server-list snapshot for both Bedrock discovery paths. */
final class PlayerCounts implements AutoCloseable {
    record Counts(int online, int maximum) {}

    private final int port;
    private final boolean statusEnabled;
    private final int configuredLimit;
    private volatile Counts latest;
    private ScheduledFuture<?> refresh;

    PlayerCounts(int port, Properties settings) {
        this.port = port;
        statusEnabled = Boolean.parseBoolean(settings.getProperty("enable-status", "true"));
        int limit;
        try {
            limit = Integer.parseInt(settings.getProperty("max-players", "20"));
        } catch (NumberFormatException invalid) {
            limit = 20; // Calcite's server.properties default
        }
        configuredLimit = Math.max(0, limit);
    }

    static PlayerCounts load(int port) {
        try {
            return new PlayerCounts(port, JavaTarget.listingSettings(Path.of("").toAbsolutePath().normalize()));
        } catch (IOException | IllegalArgumentException unavailable) {
            return new PlayerCounts(port, new Properties());
        }
    }

    Counts current(int bedrockOnline) {
        Counts snapshot = latest;
        return snapshot != null ? snapshot : new Counts(bedrockOnline, configuredLimit);
    }

    void update(JsonObject status) {
        var players = status.get("players");
        if (players == null || !players.isJsonObject()) return;
        var online = players.getAsJsonObject().get("online");
        var max = players.getAsJsonObject().get("max");
        if (online == null || !online.isJsonPrimitive() || !online.getAsJsonPrimitive().isNumber() ||
                max == null || !max.isJsonPrimitive() || !max.getAsJsonPrimitive().isNumber()) return;
        try {
            int count = Integer.parseInt(online.getAsString());
            int limit = Integer.parseInt(max.getAsString());
            if (count >= 0 && limit >= 0) latest = new Counts(count, limit);
        } catch (NumberFormatException ignored) {
            // Retain the previous complete snapshot for fractional or overflowing counts.
        }
    }

    private void refresh() {
        try {
            update(JavaTarget.probe(port));
        } catch (IOException unavailable) {
            // A missed local ping must not interrupt gameplay or clear the last good limit.
        }
    }

    void install(GeyserImpl core) throws ReflectiveOperationException {
        // Preview 398 adds a spare slot after firing the public ping event on full servers.
        // Wrap its final built-in reply, keeping Geyser's MOTD, auth flags and nonce intact.
        var lookup = MethodHandles.lookup();
        var server = core.getNetherNetServer();
        var signaling = (NetherNetHTTPServerSignaling) MethodHandles.privateLookupIn(NetherNetServer.class, lookup)
                .findVarHandle(NetherNetServer.class, "signaling", NetherNetHTTPServerSignaling.class)
                .getVolatile(server);
        var provider = MethodHandles.privateLookupIn(NetherNetHTTPServerSignaling.class, lookup)
                .findVarHandle(NetherNetHTTPServerSignaling.class, "motdProvider", MotdProvider.class);
        var original = (MotdProvider) provider.getVolatile(signaling);
        if (statusEnabled) {
            refresh();
            refresh = core.getScheduledThread().scheduleWithFixedDelay(this::refresh, 5, 5, TimeUnit.SECONDS);
        }
        MotdProvider listing = (id, peer, info) -> apply(original.getMotd(id, peer, info));
        provider.setVolatile(signaling, listing);
    }

    PongData apply(PongData pong) {
        if (pong == null) return null;
        Counts counts = current(pong.playerCount());
        return new PongData(pong.serverName(), pong.protocol(), pong.version(), pong.levelName(), pong.gameType(),
                counts.online(), counts.maximum(), pong.isEditorWorld(), pong.isHardcore(), pong.transportLayer(),
                pong.connectionType(), pong.dataVersion(), pong.onlineAuth(), pong.selfSignedAuth(), pong.nonce());
    }

    @Override public void close() {
        if (refresh != null) refresh.cancel(false);
    }
}
