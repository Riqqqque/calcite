package org.calcite.bedrock;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalChannel;
import java.nio.file.Path;
import java.util.UUID;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.geysermc.geyser.session.GeyserSession;
import org.geysermc.mcprotocollib.auth.GameProfile;
import org.geysermc.mcprotocollib.network.session.ClientNetworkSession;
import org.geysermc.mcprotocollib.protocol.ClientListener;
import org.geysermc.mcprotocollib.protocol.MinecraftProtocol;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftTypes;
import org.geysermc.mcprotocollib.protocol.data.ProtocolState;
import org.geysermc.mcprotocollib.protocol.data.handshake.HandshakeIntent;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundLoginPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.clientbound.ClientboundLoginFinishedPacket;

/** Exercise the production decoder, listener and translator without a running server. */
public final class DeliveryTest {
    private static final BedrockInbox.Delivery TRANSLATOR = new BedrockInbox.Delivery();
    private static int checks;

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
        checks++;
    }

    private static final class Link implements AutoCloseable {
        final EmbeddedChannel loop = new EmbeddedChannel();
        final LocalChannel client = new LocalChannel() {
            @Override public boolean isActive() { return true; }
            @Override public EventLoop eventLoop() { return loop.eventLoop(); }
        };
        final MinecraftProtocol protocol = new MinecraftProtocol();
        final ClientNetworkSession session;

        Link(boolean playing) {
            protocol.setUseDefaultListeners(false);
            protocol.setInboundState(ProtocolState.LOGIN);
            protocol.setOutboundState(ProtocolState.LOGIN);
            session = new ClientNetworkSession(null, protocol, Runnable::run, null, null) {
                @Override public Channel getChannel() { return client; }
            };
            session.addListener(new ClientListener(HandshakeIntent.LOGIN, false));
            check(BedrockInbox.verifyLoginFirst(session, ".player", 42L), "login guard");
            var guard = session.getListeners().getFirst();
            guard.packetReceived(session, new ClientboundLoginFinishedPacket(
                new GameProfile(new UUID(0, 42), ".player"), new UUID(0, 0), (byte) 0));
            protocol.setInboundState(ProtocolState.GAME);
            protocol.setOutboundState(ProtocolState.GAME);
            guard.packetReceived(session, new ClientboundLoginPacket(1, false, new Key[0], 4, 7, 7,
                false, true, false, null, false, false));
            check(guard == session.getListeners().getFirst(), "source guard must survive play login");
            if (playing) BedrockInbox.beginPlay(client);
        }

        BedrockInbox.Received packet(int index) {
            BedrockInbox.Received packet = frame(index);
            session.getListeners().getFirst().packetReceived(session, packet);
            return packet;
        }

        void drain() { loop.runPendingTasks(); loop.checkException(); }
        @Override public void close() { loop.finishAndReleaseAll(); }
    }

    private static BedrockInbox.Received frame(int index) {
        var body = Unpooled.buffer();
        try {
            MinecraftTypes.writeVarInt(body, index);
            MinecraftTypes.writeUUID(body, new UUID(0, 42));
            MinecraftTypes.writeVarInt(body, index);
            // A fixed-width test token exercises the queued receipt path.
            body.writeBoolean(true).writeZero(256);
            MinecraftTypes.writeString(body, "test");
            body.writeLong(100).writeLong(0);
            MinecraftTypes.writeVarInt(body, 0);
            body.writeBoolean(false);
            MinecraftTypes.writeVarInt(body, 0);
            MinecraftTypes.writeVarInt(body, 1);
            MinecraftTypes.writeComponent(body, Component.text(".player"));
            body.writeBoolean(false);
            return new BedrockInbox.Reader().deserialize(body, null);
        } finally {
            body.release();
        }
    }

    private static void counts(GeyserSession player, int messages, int acks, int disconnects, String label) {
        check(player.messages == messages && player.acknowledgements == acks &&
            player.disconnects == disconnects, label);
    }

    private static void late() {
        try (var first = new Link(true); var next = new Link(true)) {
            var player = new GeyserSession();
            player.connect(first.session);
            var late = first.packet(0);
            BedrockInbox.retire(first.client);
            check(first.client.isActive() && !player.isClosed(), "live channel during teardown");
            TRANSLATOR.translate(player, late);
            TRANSLATOR.translate(player, first.packet(0));
            first.drain();
            counts(player, 0, 0, 0, "retired callback");
            player.connect(next.session);
            TRANSLATOR.translate(player, late);
            TRANSLATOR.translate(player, next.packet(0));
            next.drain();
            counts(player, 1, 1, 0, "new session starts at index zero");
        }
    }

    private static void replacement() {
        try (var first = new Link(true); var next = new Link(true)) {
            var player = new GeyserSession();
            player.connect(first.session);
            var delayed = first.packet(0);
            player.connect(next.session);
            TRANSLATOR.translate(player, delayed);
            var earlier = next.packet(0);
            BedrockInbox.beginPlay(next.client);
            TRANSLATOR.translate(player, earlier);
            first.drain();
            next.drain();
            counts(player, 0, 0, 0, "wrong transport or replaced play window");
            TRANSLATOR.translate(player, next.packet(0));
            counts(player, 1, 0, 0, "acknowledgement must be deferred");
            player.connect(first.session);
            next.drain();
            counts(player, 1, 0, 0, "queued receipt crossed sessions");
        }
    }

    private static void duringDelivery() {
        for (String event : new String[] {"retire", "replace", "reconfigure", "close", "failure"}) {
            try (var first = new Link(true); var next = new Link(true)) {
                var player = new GeyserSession();
                player.connect(first.session);
                player.onMessage = () -> {
                    switch (event) {
                        case "retire" -> BedrockInbox.retire(first.client);
                        case "replace" -> player.connect(next.session);
                        case "reconfigure" -> BedrockInbox.beginPlay(first.client);
                        case "close" -> player.getUpstream().closed = true;
                        case "failure" -> throw new IllegalStateException("active handoff failed");
                    }
                };
                TRANSLATOR.translate(player, first.packet(0));
                first.drain();
                next.drain();
                counts(player, 1, 0, event.equals("failure") ? 1 : 0, event);
            }
        }
    }

    private static void activeFailures() {
        for (String failure : new String[] {"missing", "unbound", "gap", "wrong phase"}) {
            try (var link = new Link(!failure.equals("missing"))) {
                var player = new GeyserSession();
                player.connect(link.session);
                var packet = failure.equals("unbound") ? frame(0) : link.packet(failure.equals("gap") ? 1 : 0);
                if (failure.equals("wrong phase")) link.protocol.setOutboundState(ProtocolState.CONFIGURATION);
                TRANSLATOR.translate(player, packet);
                link.drain();
                counts(player, 0, 0, 1, failure);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var loaded = BedrockInbox.class.getProtectionDomain().getCodeSource().getLocation();
        check(Path.of(loaded.toURI()).toRealPath().equals(Path.of(args[0]).toRealPath()), "wrong adapter");
        late();
        replacement();
        duringDelivery();
        activeFailures();
        System.out.println("Delivery tests passed " + checks + " checks");
    }
}
