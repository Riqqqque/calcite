package org.calcite.bedrock;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.BitSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.cloudburstmc.math.vector.Vector3i;
import org.cloudburstmc.nbt.NbtMap;
import org.geysermc.geyser.registry.PacketTranslatorRegistry;
import org.geysermc.geyser.session.GeyserSession;
import org.geysermc.geyser.translator.protocol.PacketTranslator;
import org.geysermc.mcprotocollib.auth.GameProfile;
import org.geysermc.mcprotocollib.network.Session;
import org.geysermc.mcprotocollib.network.event.session.PacketSendingEvent;
import org.geysermc.mcprotocollib.network.event.session.SessionAdapter;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.network.session.ClientNetworkSession;
import org.geysermc.mcprotocollib.protocol.MinecraftProtocol;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftCodec;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftTypes;
import org.geysermc.mcprotocollib.protocol.data.ProtocolState;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.HandPreference;
import org.geysermc.mcprotocollib.protocol.data.game.level.block.BlockEntityType;
import org.geysermc.mcprotocollib.protocol.data.game.setting.ChatVisibility;
import org.geysermc.mcprotocollib.protocol.data.game.setting.ParticleStatus;
import org.geysermc.mcprotocollib.protocol.data.game.setting.SkinPart;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundClientInformationPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundLoginPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundPlayerChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundBlockEntityDataPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatAckPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandSignedPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.clientbound.ClientboundLoginFinishedPacket;

/** Preview 398 with the test Geyser endpoints, real MCProtocolLib dispatch and no sockets or accounts. */
public final class JavaChatTest {
    private static final int PORT = 25565;
    private static final BedrockInbox.JavaChat CHAT = new BedrockInbox.JavaChat();

    private static final int CHAT_ID = MinecraftCodec.CODEC.getCodec(ProtocolState.GAME)
        .getClientboundId(ClientboundPlayerChatPacket.class);

    static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    static final class Link implements AutoCloseable {
        final GeyserSession player;
        final MinecraftProtocol protocol = new MinecraftProtocol();
        final EmbeddedChannel client;
        final ClientNetworkSession session;
        final ClientboundLoginFinishedPacket login = new ClientboundLoginFinishedPacket(
            new GameProfile(new UUID(1, 2), "Player"), new UUID(0, 0), (byte) 0);
        int logins;

        Link(GeyserSession player, int port) {
            this.player = player;
            client = new EmbeddedChannel() {
                @Override protected SocketAddress remoteAddress0() {
                    return new InetSocketAddress("127.0.0.1", port);
                }
            };
            protocol.setUseDefaultListeners(false);
            protocol.setInboundState(ProtocolState.CONFIGURATION);
            protocol.setOutboundState(ProtocolState.CONFIGURATION);
            session = new ClientNetworkSession(null, protocol, Runnable::run, null, null) {
                @Override public Channel getChannel() { return client; }
            };
            player.connect(session);
            var hook = new BedrockInbox.JavaLogin(new PacketTranslator<ClientboundLoginFinishedPacket>() {
                @Override public void translate(GeyserSession owner, ClientboundLoginFinishedPacket packet) {
                    check(owner == player && packet == login, "stock login changed");
                    logins++;
                    settings();
                }
            }, PORT);
            // Use the pinned registry with the synchronous dispatch of GeyserSessionAdapter.
            var registry = PacketTranslatorRegistry.<Packet>create();
            registry.register(ClientboundLoginFinishedPacket.class, hook);
            registry.register(BedrockInbox.Received.class, CHAT);
            registry.register(ClientboundPlayerChatPacket.class, CHAT);
            session.addListener(new SessionAdapter() {
                @Override public void packetReceived(Session source, Packet packet) {
                    if (packet instanceof ClientboundLoginFinishedPacket || packet instanceof ClientboundPlayerChatPacket)
                        registry.translate(packet.getClass(), packet, player, true);
                }
            });
            session.callPacketReceived(login);
        }

        Link(GeyserSession player) {
            this(player, PORT);
            check(logins == 1 && session.getListeners().size() == 2, "post-login hook");
            play();
        }

        void settings() {
            var original = new ServerboundClientInformationPacket("en_us", 7, ChatVisibility.FULL,
                false, List.of(SkinPart.CAPE), HandPreference.LEFT_HAND, false, false, ParticleStatus.MINIMAL);
            var event = new PacketSendingEvent(session, original);
            session.callEvent(event);
            check(!event.isCancelled() && event.getPacket().equals(original.withTextFilteringEnabled(true)),
                "client settings lost the requested filter");
            var cancelled = new PacketSendingEvent(session, original);
            cancelled.setCancelled(true);
            session.callEvent(cancelled);
            check(cancelled.isCancelled() && cancelled.getPacket() == original, "cancelled settings");
        }

        void untouched(Packet packet) {
            var event = new PacketSendingEvent(session, packet);
            session.callEvent(event);
            check(!event.isCancelled() && event.getPacket() == packet, "rewrote outbound Java traffic");
        }

        void play() {
            protocol.setInboundState(ProtocolState.GAME);
            protocol.setOutboundState(ProtocolState.GAME);
            session.callPacketReceived(new ClientboundLoginPacket(1, false, new Key[0], 4, 7, 7,
                false, true, false, null, true, true));
        }

        void receive(int index, int marker, int mask) { session.callPacketReceived(frame(index, marker, mask)); }
        void drain() { client.runPendingTasks(); client.checkException(); }
        @Override public void close() { client.finishAndReleaseAll(); }
    }

    // Synthetic fixed-size markers exercise receipt accounting. No message is signed here.
    static BedrockInbox.Received frame(int index, int marker, int mask) {
        var body = Unpooled.buffer();
        try {
            MinecraftTypes.writeVarInt(body, index);
            MinecraftTypes.writeUUID(body, new UUID(1, 2));
            MinecraftTypes.writeVarInt(body, index);
            body.writeBoolean(marker >= 0);
            if (marker >= 0) body.writeInt(marker).writeZero(252);
            MinecraftTypes.writeString(body, "test");
            body.writeLong(100).writeLong(0);
            MinecraftTypes.writeVarInt(body, 0);
            body.writeBoolean(mask != 0);
            if (mask != 0) MinecraftTypes.writeComponent(body, Component.text("unmasked decoration"));
            MinecraftTypes.writeVarInt(body, mask);
            if (mask == 2) body.writeByte(1).writeByte(4);
            MinecraftTypes.writeVarInt(body, 1);
            MinecraftTypes.writeComponent(body, Component.text("Player"));
            body.writeBoolean(false);
            return (BedrockInbox.Received) MinecraftCodec.CODEC.getCodec(ProtocolState.GAME)
                .createClientboundPacket(CHAT_ID, body);
        } finally {
            body.release();
        }
    }

    static void traffic() {
        var player = new GeyserSession();
        var hints = new AtomicInteger();
        BedrockInbox.observeHeads(packet -> {
            hints.incrementAndGet();
            throw new IllegalStateException("optional observer failure");
        });
        try (var link = new Link(player)) {
            check(hints.get() == 0, "login packet passed to optional observer");
            link.session.callPacketReceived(new ClientboundBlockEntityDataPacket(
                Vector3i.ZERO, BlockEntityType.SKULL, NbtMap.EMPTY));
            link.settings();
            link.untouched(new ServerboundChatPacket("ordinary", 7, 0, null, 0, new BitSet(), 0));
            link.untouched(new ServerboundChatPacket("signed", 7, 1, new byte[256], 4, BitSet.valueOf(new long[]{1}), 2));
            link.untouched(new ServerboundChatCommandSignedPacket("msg player hi", 7, 0, List.of(), 0, new BitSet(), (byte) 0));
            link.untouched(new ServerboundChatAckPacket(3));
            for (int i = 0; i < 4100; i++) {
                link.receive(i, i, 0);
                if ((i & 15) == 15) link.drain();
            }
            link.drain();
            check(player.messages == 4100 && player.acknowledgements == 4100, "receipt count");
            link.receive(4100, -1, 0);
            link.receive(4101, 4099, 0);
            link.receive(4102, -1, 1);
            player.expectedText = "te#t";
            link.receive(4103, 4100, 2);
            link.drain();
            check(player.messages == 4103 && player.acknowledgements == 4101, "duplicate or filter");
            check(player.disconnects == 0 && hints.get() == 1, "observer disturbed chat");
        } finally {
            BedrockInbox.observeHeads(null);
        }
    }

    static void reconnect() {
        var player = new GeyserSession();
        try (var old = new Link(player)) {
            old.receive(0, 1, 0);
            var delayed = frame(1, 2, 0);
            CHAT.translate(player, delayed);
            old.play();
            old.session.getListeners().getLast().packetReceived(old.session, delayed);
            old.drain();
            check(player.messages == 1 && player.acknowledgements == 0, "old window survived reconfiguration");
            old.receive(0, 2, 0);
            try (var next = new Link(player)) {
                old.drain();
                old.receive(1, 3, 0);
                next.receive(0, 2, 0);
                next.drain();
                check(player.messages == 3 && player.acknowledgements == 1, "receipt crossed sessions");
                next.receive(1, 3, 0);
                BedrockInbox.retire(next.client);
                next.play();
                next.receive(0, 4, 0);
                next.drain();
                check(player.messages == 4 && player.acknowledgements == 1, "retired session revived");
                check(player.disconnects == 0, "retired callback disconnected replacement");
            }
        }
    }

    static void invalid() {
        var other = new GeyserSession();
        try (var link = new Link(other, PORT + 1)) {
            check(link.logins == 0 && other.disconnects == 1, "wrong port");
        }
        for (int reason = 0; reason < 3; reason++) {
            var player = new GeyserSession();
            try (var link = new Link(player)) {
                if (reason == 0) link.receive(1, 3, 0);
                if (reason == 1) link.receive(0, 1, 1);
                if (reason == 2) link.session.getListeners().getLast().packetReceived(link.session, frame(0, 2, 0));
                link.drain();
                check(player.disconnects == 1 && player.messages == 0 && player.acknowledgements == 0,
                    "malformed or unbound packet accepted");
            }
        }
    }

    public static void main(String[] args) {
        MinecraftCodec.CODEC.getCodec(ProtocolState.GAME).registerClientbound(
            CHAT_ID, ClientboundPlayerChatPacket.class, new BedrockInbox.Reader());
        traffic();
        reconnect();
        invalid();
        System.out.println("Java inbox checked 4100 receipts, filters, reconnects and unchanged outbound chat");
    }
}
