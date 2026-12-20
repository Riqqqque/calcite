package org.calcite.bedrock;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.local.LocalChannel;
import io.netty.util.AttributeKey;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.geysermc.geyser.GeyserImpl;
import org.geysermc.geyser.api.event.EventRegistrar;
import org.geysermc.geyser.api.event.bedrock.SessionDisconnectEvent;
import org.geysermc.geyser.api.network.AuthType;
import org.geysermc.geyser.registry.Registries;
import org.geysermc.geyser.session.GeyserSession;
import org.geysermc.geyser.translator.protocol.PacketTranslator;
import org.geysermc.geyser.translator.protocol.java.JavaLoginFinishedTranslator;
import org.geysermc.geyser.translator.protocol.java.JavaPlayerChatTranslator;
import org.geysermc.geyser.translator.text.MessageTranslator;
import org.geysermc.mcprotocollib.network.Session;
import org.geysermc.mcprotocollib.network.codec.PacketDefinition;
import org.geysermc.mcprotocollib.network.codec.PacketSerializer;
import org.geysermc.mcprotocollib.network.event.session.PacketSendingEvent;
import org.geysermc.mcprotocollib.network.event.session.SessionAdapter;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.network.packet.PacketRegistry;
import org.geysermc.mcprotocollib.network.session.ClientNetworkSession;
import org.geysermc.mcprotocollib.protocol.ClientListener;
import org.geysermc.mcprotocollib.protocol.MinecraftProtocol;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftCodec;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftTypes;
import org.geysermc.mcprotocollib.protocol.data.ProtocolState;
import org.geysermc.mcprotocollib.protocol.data.game.chat.ChatFilterType;
import org.geysermc.mcprotocollib.protocol.data.game.chat.MessageSignature;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundClientInformationPacket;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundCustomPayloadPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundLoginPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundPlayerChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundBlockEntityDataPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundLevelChunkWithLightPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatAckPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.clientbound.ClientboundLoginFinishedPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.serverbound.ServerboundLoginAcknowledgedPacket;

/** Login and chat compatibility for the embedded protocol 779 translator. */
final class BedrockInbox extends ChannelOutboundHandlerAdapter {
    private static final AttributeKey<Receipts> STATE = AttributeKey.valueOf(BedrockInbox.class, "receipts");
    private static final Receipts RETIRED = new Receipts();

    static void retire(Channel channel) { channel.attr(STATE).set(RETIRED); }
    static boolean retired(Channel channel) { return channel.attr(STATE).get() == RETIRED; }

    // Disconnect can arrive ahead of a queued login or ack. No callback on
    // the old channel may reopen a retired play session.
    static void beginPlay(Channel channel) {
        var state = channel.attr(STATE);
        var next = new Receipts();
        for (;;) {
            var previous = state.get();
            if (previous == RETIRED || state.compareAndSet(previous, next)) return;
        }
    }

    static Receipts current(Channel channel) {
        var state = channel.attr(STATE).get();
        return state == RETIRED ? null : state;
    }
    private static final Reader READER = new Reader();
    private static volatile AuthType installed;

    private final MinecraftProtocol protocol;
    private boolean pending;

    BedrockInbox(Session session) {
        protocol = session.getPacketProtocol();
    }

    // Protocol 779 resumes reads inside the login acknowledgement callback,
    // before it installs compression. A LocalChannel can deliver an entire
    // queued configuration immediately. Ask for the read after the callback.
    @Override public void read(ChannelHandlerContext ctx) {
        if (!ctx.channel().config().isAutoRead()) {
            ctx.read();
            return;
        }
        if (pending) return;
        if (protocol.getInboundState() != ProtocolState.CONFIGURATION ||
            protocol.getOutboundState() != ProtocolState.LOGIN) {
            ctx.read();
            return;
        }
        pending = true;
        try {
            ctx.executor().execute(() -> resume(ctx));
        } catch (RejectedExecutionException unavailable) {
            ctx.close();
        }
    }

    private void resume(ChannelHandlerContext ctx) {
        Channel client = ctx.channel();
        if (!client.isActive()) return;
        if (protocol.getOutboundState() == ProtocolState.LOGIN) {
            ctx.close();
            return;
        }
        if (!ctx.isRemoved()) ctx.pipeline().remove(this);
        if (client.config().isAutoRead()) client.read();
    }

    // The registry belongs to the embedded translator. Install once before
    // accepting any accounts and reject another translator in this JVM.
    static synchronized void install() {
        installChat(new Delivery());
        installed = AuthType.FLOODGATE;
    }

    static synchronized void installJava(GeyserImpl core) {
        var config = core.config().java();
        var translators = Registries.JAVA_PACKET_TRANSLATORS;
        if (config.authType() != AuthType.ONLINE || !"127.0.0.1".equals(config.address()) ||
            config.port() < 1 || config.port() > 65535 ||
            !(translators.get(ClientboundLoginFinishedPacket.class) instanceof JavaLoginFinishedTranslator original) ||
            original.getClass() != JavaLoginFinishedTranslator.class) {
            throw new IllegalStateException("Unexpected Java login translator");
        }
        var login = new JavaLogin(original, config.port());
        installChat(new JavaChat());
        translators.register(ClientboundLoginFinishedPacket.class, login);
        core.eventBus().subscribe(login, SessionDisconnectEvent.class, login::disconnected);
        installed = AuthType.ONLINE;
    }

    private static void installChat(PacketTranslator<ClientboundPlayerChatPacket> recipient) {
        if (installed != null || MinecraftCodec.CODEC.getProtocolVersion() != 779) {
            throw new IllegalStateException("Unexpected chat protocol or duplicate adapter");
        }
        var game = MinecraftCodec.CODEC.getCodec(ProtocolState.GAME);
        var translators = Registries.JAVA_PACKET_TRANSLATORS;
        int id = game.getClientboundId(ClientboundPlayerChatPacket.class);
        if (game.getClientboundClass(id) != ClientboundPlayerChatPacket.class ||
            !(translators.get(ClientboundPlayerChatPacket.class) instanceof JavaPlayerChatTranslator) ||
            translators.get(Received.class) != null) {
            throw new IllegalStateException("Unexpected player chat registration");
        }
        translators.register(Received.class, recipient);
        translators.register(ClientboundPlayerChatPacket.class, recipient);
        game.registerClientbound(id, ClientboundPlayerChatPacket.class, READER);
    }

    // A direct Java login never grants readiness to the local identity provider.
    static boolean ready() { return installed == AuthType.FLOODGATE; }

    // The translator runs synchronously in Geyser's session listener. Its packet has
    // no source channel. Snapshot the play window and require the following
    // MCProtocolLib listener to confirm the source before delivery. A reconnect
    // or new play login between the two callbacks invalidates the old window.
    static final class JavaChat extends PacketTranslator<ClientboundPlayerChatPacket> {
        @Override public void translate(GeyserSession player, ClientboundPlayerChatPacket packet) {
            if (player.isClosed() || player.getUpstream().isClosed()) return;
            var downstream = player.getDownstream();
            Session session = downstream == null ? null : downstream.getSession();
            Channel client = session == null ? null : session.getChannel();
            if (client == null || !client.isActive() || retired(client)) return;
            if (!(packet instanceof Received frame) || frame.source != null || client.attr(ONLINE).get() == null) {
                player.disconnect("Unexpected player chat");
                return;
            }
            frame.bind(session, client);
        }
    }

    static final class JavaLogin extends PacketTranslator<ClientboundLoginFinishedPacket> implements EventRegistrar {
        private final PacketTranslator<ClientboundLoginFinishedPacket> original;
        private final int port;
        private final Delivery delivery = new Delivery(true);

        JavaLogin(PacketTranslator<ClientboundLoginFinishedPacket> original, int port) {
            this.original = original;
            this.port = port;
        }

        // The normal protocol listener has completed Java login. Attach before the
        // stock translator requests the first client settings. Never reorder the
        // protocol listeners, inspect credentials or intercept outbound chat.
        @Override public void translate(GeyserSession player, ClientboundLoginFinishedPacket login) {
            var downstream = player.getDownstream();
            Session session = downstream == null ? null : downstream.getSession();
            Channel client = session == null ? null : session.getChannel();
            if (player.isClosed() || player.getUpstream().isClosed() ||
                !(session instanceof ClientNetworkSession) || session.getPacketProtocol().getCodec() != MinecraftCodec.CODEC ||
                client == null || client instanceof LocalChannel || !client.isActive() || retired(client) ||
                !(client.remoteAddress() instanceof InetSocketAddress remote) || remote.getAddress() == null ||
                !"127.0.0.1".equals(remote.getAddress().getHostAddress()) || remote.getPort() != port ||
                client.attr(ONLINE).setIfAbsent(true) != null) {
                player.disconnect("Unexpected Java connection");
                return;
            }
            client.closeFuture().addListener(done -> retire(client));
            session.addListener(new SessionAdapter() {
                private boolean active(Session source) {
                    var current = player.getDownstream();
                    return source == session && session.getChannel() == client && current != null &&
                        current.getSession() == session && client.isActive() && !retired(client) &&
                        !player.isClosed() && !player.getUpstream().isClosed();
                }

                @Override public void packetSending(PacketSendingEvent event) {
                    if (event.getPacket() instanceof ServerboundClientInformationPacket && active(event.getSession()))
                        requestFiltering(event);
                }

                @Override public void packetReceived(Session source, Packet packet) {
                    if (!active(source)) return;
                    if (packet instanceof ClientboundLoginPacket) beginPlay(client);
                    if (packet instanceof Received frame) {
                        if (frame.source != source || frame.client != client) {
                            player.disconnect("Unexpected chat recipient");
                            return;
                        }
                        delivery.translate(player, frame);
                    } else observePacket(client, packet);
                }
            });
            original.translate(player, login);
        }

        void disconnected(SessionDisconnectEvent event) {
            if (!(event.connection() instanceof GeyserSession player)) return;
            var downstream = player.getDownstream();
            var session = downstream == null ? null : downstream.getSession();
            Channel client = session == null ? null : session.getChannel();
            if (client != null && client.attr(ONLINE).get() != null) retire(client);
        }
    }

    private static final AttributeKey<Boolean> ONLINE = AttributeKey.valueOf(BedrockInbox.class, "online");
    private static volatile Consumer<Packet> heads;

    static void observeHeads(Consumer<Packet> observer) { heads = observer; }

    private static void observePacket(Channel client, Packet packet) {
        var observer = heads;
        if (observer == null || !(packet instanceof ClientboundBlockEntityDataPacket ||
            packet instanceof ClientboundLevelChunkWithLightPacket) || !client.isActive() || current(client) == null) return;
        try {
            observer.accept(packet);
        } catch (RuntimeException | LinkageError ignored) {
            // Optional appearance hints must never interrupt play.
        }
    }

    // Called only after the ordinary Bedrock identity and both ends of the
    // in-process connection match, before the Java login is sent.
    static boolean attach(Session session, Channel client, String name, long xuid) {
        if (!ready() || !(client instanceof LocalChannel) || session.getChannel() != client ||
            !client.isActive() || !client.eventLoop().inEventLoop() ||
            session.getPacketProtocol().getCodec() != MinecraftCodec.CODEC) return false;
        PacketRegistry game = session.getPacketProtocol().getCodec().getCodec(ProtocolState.GAME);
        int id = game.getClientboundId(ClientboundPlayerChatPacket.class);
        Object activeReader = game.getClientboundDefinition(id).getSerializer();
        if (activeReader != READER || !verifyLoginFirst(session, name, xuid)) return false;
        if (!(session instanceof ChannelHandler handler)) return false;
        ChannelHandlerContext network = client.pipeline().context(handler);
        if (network == null || network.handler() != handler || network.channel() != client ||
            network.executor() != client.eventLoop()) return false;
        var gate = new BedrockInbox(session);
        client.pipeline().addBefore(network.name(), "calcite-login-read", gate);
        if (client.pipeline().context(gate) == null) return false;
        session.addListener(new SessionAdapter() {
            @Override public void packetSending(PacketSendingEvent event) {
                if (event.getSession() != session || event.isCancelled()) return;
                requestFiltering(event);
                if (event.getPacket() instanceof ServerboundChatPacket) {
                    boolean playing = session.getChannel() == client && client.isActive() &&
                        current(client) != null &&
                        session.getPacketProtocol().getInboundState() == ProtocolState.GAME &&
                        session.getPacketProtocol().getOutboundState() == ProtocolState.GAME;
                    relayChat(event, playing);
                }
            }

            @Override public void packetReceived(Session source, Packet packet) {
                // Calcite starts a new last-seen window upon every play login,
                // including a return to play after registry synchronization.
                if (source != session || session.getChannel() != client) return;
                if (packet instanceof ClientboundLoginPacket) beginPlay(client);
                observePacket(client, packet);
            }
        });
        return true;
    }

    // The stock ClientListener immediately acknowledges login success. The
    // protocol library dispatches in registration order and stops on an
    // exception. Keep the original instances, including all login state.
    static boolean verifyLoginFirst(Session session, String name, long xuid) {
        if (name == null || name.length() < 2 || name.length() > 16 || name.charAt(0) != '.' || xuid <= 0 ||
            session.getPacketProtocol().getInboundState() != ProtocolState.LOGIN ||
            session.getPacketProtocol().getOutboundState() != ProtocolState.LOGIN) return false;
        var before = List.copyOf(session.getListeners());
        if (before.isEmpty() || before.getFirst().getClass() != ClientListener.class) return false;
        UUID expected = new UUID(0, xuid);
        var check = new SessionAdapter() {
            private volatile boolean accepted;
            private volatile boolean failed;

            private IllegalStateException reject() {
                failed = true;
                return new IllegalStateException("Unexpected Java login profile");
            }

            @Override public void packetReceived(Session source, Packet packet) {
                if (failed || source != session) throw reject();
                if (packet instanceof ClientboundLoginFinishedPacket finished) {
                    var profile = finished.getProfile();
                    if (accepted || source.getPacketProtocol().getInboundState() != ProtocolState.LOGIN ||
                        source.getPacketProtocol().getOutboundState() != ProtocolState.LOGIN ||
                        profile == null || !name.equals(profile.getName()) || !expected.equals(profile.getId())) {
                        throw reject();
                    }
                    accepted = true;
                } else if (!accepted && source.getPacketProtocol().getInboundState() != ProtocolState.LOGIN) {
                    throw reject();
                } else if (packet instanceof ClientboundLoginPacket) {
                    if (!accepted || source.getPacketProtocol().getInboundState() != ProtocolState.GAME) throw reject();
                } else if (packet instanceof Received chat) {
                    // This listener runs before the translator. Bind chat to
                    // its source even if the player has since reconnected.
                    if (!accepted) throw reject();
                    chat.bind(source, source.getChannel());
                }
            }

            @Override public void packetSending(PacketSendingEvent event) {
                if (event.getPacket() instanceof ServerboundLoginAcknowledgedPacket &&
                    (failed || !accepted || event.getSession() != session)) {
                    event.setCancelled(true);
                    throw reject();
                }
            }
        };
        // Session offers add/remove but no prepend operation. This runs on
        // the client loop with the backend still unopened.
        session.addListener(check);
        for (var listener : before) {
            session.removeListener(listener);
            session.addListener(listener);
        }
        var after = session.getListeners();
        if (after.size() != before.size() + 1 || after.getFirst() != check) return false;
        for (int i = 0; i < before.size(); i++) {
            if (after.get(i + 1) != before.get(i)) return false;
        }
        return true;
    }

    // The preview sends filtering=false at login and on every settings
    // refresh. Request the server's filtered view for this client only.
    // The server can otherwise replace a partial mask with PASS_THROUGH.
    // The pinned translator emits plain text without a Java signature or receipts.
    // Its normal chat is a separate application message. Keep commands, signed
    // packets, receipt updates and all Java login state on their original paths.
    static void relayChat(PacketSendingEvent event, boolean playing) {
        if (event.isCancelled() || !(event.getPacket() instanceof ServerboundChatPacket chat) ||
            chat.getSignature() != null || chat.getOffset() != 0 || chat.getChecksum() != 0 ||
            chat.getSalt() != 0 || !chat.getAcknowledgedMessages().isEmpty()) return;
        String text = chat.getMessage();
        if (!playing || text.length() > 256 || text.isBlank() || text.stripLeading().startsWith("/") ||
            text.codePoints().anyMatch(c -> c < 32 || c == 127 || c == 167) ||
            !StandardCharsets.UTF_8.newEncoder().canEncode(text)) {
            event.setCancelled(true);
            return;
        }
        event.setPacket(new ServerboundCustomPayloadPacket(
            Key.key("calcite", "local_chat_v1"), text.getBytes(StandardCharsets.UTF_8)));
    }

    static void requestFiltering(PacketSendingEvent event) {
        if (!event.isCancelled() && event.getPacket() instanceof ServerboundClientInformationPacket settings &&
            !settings.isTextFilteringEnabled()) {
            event.setPacket(settings.withTextFilteringEnabled(true));
        }
    }

    static final class Received extends ClientboundPlayerChatPacket {
        final Component visible;
        private Session source;
        private Channel client;
        private Receipts window;

        private void bind(Session session, Channel channel) {
            if (source != null) throw invalid();
            source = session;
            client = channel;
            window = current(channel);
        }

        private Received(ClientboundPlayerChatPacket packet, byte[] mask) {
            super(packet.getGlobalIndex(), packet.getSender(), packet.getIndex(),
                packet.getMessageSignature(), packet.getContent(), packet.getTimeStamp(),
                packet.getSalt(), packet.getLastSeenMessages(), packet.getUnsignedContent(),
                packet.getFilterMask(), packet.getChatType(), packet.getName(), packet.getTargetName());
            visible = switch (getFilterMask()) {
                case PASS_THROUGH -> getUnsignedContent() == null ? Component.text(getContent()) : getUnsignedContent();
                case FULLY_FILTERED -> null;
                // The filter positions refer to the original text. A decorated
                // or unsigned component could still contain the hidden words.
                case PARTIALLY_FILTERED -> Component.text(masked(getContent(), mask));
            };
        }
    }

    static String masked(String content, byte[] bits) {
        if (bits == null || bits.length > (content.length() + 7) / 8) throw invalid();
        char[] text = content.toCharArray();
        for (int i = 0; i < bits.length * 8; i++) {
            if ((bits[i / 8] & (1 << (i % 8))) == 0) continue;
            if (i >= text.length) throw invalid();
            text[i] = '#';
        }
        // A mask can split a surrogate pair. Never send an unpaired surrogate
        // to the Bedrock encoder, or restore the hidden unit.
        for (int i = 0; i < text.length; i++) {
            if (!Character.isSurrogate(text[i])) continue;
            if (i + 1 < text.length && Character.isSurrogatePair(text[i], text[i + 1])) {
                ++i;
            } else {
                text[i] = '\ufffd';
            }
        }
        return new String(text);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid protocol 779 player chat");
    }

    // The pinned packet class knows the filter enum, but expects the chat
    // type directly after it. Protocol 779 also sends a byte array for
    // partial masks. Separate that array, then let the original decoder
    // parse all the fields, including the untouched signed body.
    static final class Reader implements PacketSerializer<ClientboundPlayerChatPacket> {
        @Override public void serialize(ByteBuf out, ClientboundPlayerChatPacket packet) {
            throw new UnsupportedOperationException("Receive-only player chat");
        }

        @Override public Received deserialize(ByteBuf in, PacketDefinition<ClientboundPlayerChatPacket> definition) {
            ByteBuf scan = in.duplicate();
            MinecraftTypes.readVarInt(scan); // global index
            scan.skipBytes(16); // UUID
            MinecraftTypes.readVarInt(scan); // sender index
            if (present(scan)) scan.skipBytes(256);
            int contentLength = MinecraftTypes.readVarInt(scan);
            if (contentLength < 0 || contentLength > 3 * 256) throw invalid();
            scan.skipBytes(contentLength + 16); // UTF-8 plus timestamp and salt
            int count = MinecraftTypes.readVarInt(scan);
            if (count < 0 || count > 20) throw invalid();
            for (int i = 0; i < count; ++i) MessageSignature.read(scan);
            if (present(scan)) MinecraftTypes.readComponent(scan);
            int kind = MinecraftTypes.readVarInt(scan);
            if (kind == 0 || kind == 1) return decode(in, null);
            if (kind != 2) throw invalid();

            int head = in.readableBytes() - scan.readableBytes();
            int n = MinecraftTypes.readVarInt(scan);
            if (n < 0 || n > 32 || n > scan.readableBytes()) throw invalid();
            byte[] bits = new byte[n];
            scan.readBytes(bits);
            ByteBuf normalized = in.alloc().buffer(head + scan.readableBytes());
            try {
                normalized.writeBytes(in, in.readerIndex(), head);
                normalized.writeBytes(scan);
                Received packet = decode(normalized, bits);
                in.readerIndex(in.writerIndex());
                return packet;
            } finally {
                normalized.release();
            }
        }

        private static Received decode(ByteBuf wire, byte[] mask) {
            var packet = new ClientboundPlayerChatPacket(wire);
            if (wire.isReadable() || (mask != null) != (packet.getFilterMask() == ChatFilterType.PARTIALLY_FILTERED)) {
                throw invalid();
            }
            return new Received(packet, mask);
        }

        private static boolean present(ByteBuf input) {
            int flag = input.readUnsignedByte();
            if (flag > 1) throw invalid();
            return flag == 1;
        }
    }

    // Confined to the ordered Geyser packet callback for a single connection.
    // If a handoff fails, never let a subsequent receipt skip over the gap.
    static final class Receipts {
        private int next;
        private byte[] last;
        private boolean interrupted;

        void accept(int index, byte[] signature, Runnable deliver, Consumer<ServerboundChatAckPacket> acknowledge) {
            if (interrupted || index != next) {
                interrupted = true;
                throw invalid();
            }
            interrupted = true;
            if (deliver != null) {
                deliver.run();
            } else if (signature != null) {
                // Calcite omits fully filtered recipients. No delivery means
                // no receipt, including on an unexpected signed hidden frame.
                throw invalid();
            }
            // Match LastSeenValidator.add_pending. It ignores consecutive
            // copies of a signature even if unsigned messages intervened.
            if (signature != null && !Arrays.equals(last, signature)) {
                last = signature.clone();
                acknowledge.accept(new ServerboundChatAckPacket(1));
            }
            next++;
            interrupted = false;
        }
    }

    static final class Delivery extends PacketTranslator<ClientboundPlayerChatPacket> {
        private final boolean direct;
        Delivery() { this(false); }
        private Delivery(boolean direct) { this.direct = direct; }

        private boolean owns(Channel channel) {
            return direct ? channel != null && channel.attr(ONLINE).get() != null : channel instanceof LocalChannel;
        }

        @Override public void translate(GeyserSession player, ClientboundPlayerChatPacket incoming) {
            Received packet = incoming instanceof Received received ? received : null;
            try {
                if (stale(player, packet)) return;
                if (packet == null || packet.source == null) throw invalid();
                Session session = packet.source;
                Channel channel = packet.client;
                var receipts = packet.window;
                if (!owns(channel) || receipts == null ||
                    current(channel) != receipts || !open(player, session, channel)) throw invalid();
                Runnable deliver = packet.visible == null ? null : () -> {
                    if (current(channel) != receipts || !open(player, session, channel)) throw invalid();
                    MessageTranslator.handleChatPacket(player, packet.visible, packet.getChatType(),
                        packet.getTargetName(), packet.getName(), packet.getSender());
                    if (current(channel) != receipts || !open(player, session, channel)) throw invalid();
                };
                receipts.accept(packet.getGlobalIndex(), packet.getMessageSignature(), deliver, ack -> {
                    // The packet executor and the transport run on different
                    // loops. Never write a receipt into a later play session.
                    channel.eventLoop().execute(() -> {
                        if (current(channel) != receipts || !open(player, session, channel)) return;
                        player.sendDownstreamGamePacket(ack);
                    });
                });
            } catch (RuntimeException failure) {
                if (!stale(player, packet)) player.disconnect("Player chat delivery failed");
            }
        }

        // A disconnect event retires its channel before Geyser closes the
        // player. A delayed callback must neither write to nor disconnect a
        // replacement. Missing state on the same live connection still fails.
        private static boolean stale(GeyserSession player, Received packet) {
            if (player.isClosed() || player.getUpstream().isClosed()) return true;
            if (packet == null || packet.source == null) return false;
            if (retired(packet.client)) return true;
            var downstream = player.getDownstream();
            var session = downstream == null ? null : downstream.getSession();
            if (session != null && session != packet.source) return true;
            var channel = packet.source.getChannel();
            if (channel != null && channel != packet.client) return true;
            var active = current(packet.client);
            return active != null && packet.window != null && active != packet.window;
        }

        private static boolean open(GeyserSession player, Session session, Channel channel) {
            var downstream = player.getDownstream();
            return !player.isClosed() && !player.getUpstream().isClosed() &&
                downstream != null && downstream.getSession() == session &&
                session.getChannel() == channel && channel.isActive() && !retired(channel) &&
                session.getPacketProtocol().getOutboundState() == ProtocolState.GAME;
        }
    }
}
